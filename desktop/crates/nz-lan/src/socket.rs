//! The UDP socket of an [`Endpoint`](crate::transport::Endpoint), closed when the
//! endpoint says so.
//!
//! quinn keeps its socket for as long as ANY handle lives: the endpoint, its driver,
//! and every `Connection` clone a loop, a transfer or a peer list still holds. So
//! `close()` returned, the screen said « Éteint », and the port stayed bound until
//! the last of them let go: a node switched off that still held a socket on the
//! network (30 runs in 40 of `switching_the_feature_off_stops_everything`). Here the
//! real socket has ONE owner, and [`LanSocket::release`] drops it.

use std::io::{self, IoSliceMut};
use std::net::SocketAddr;
use std::pin::Pin;
use std::sync::{Arc, RwLock, RwLockReadGuard};
use std::task::{Context, Poll};

use quinn::udp::{RecvMeta, Transmit};
use quinn::{AsyncUdpSocket, Runtime, TokioRuntime, UdpPoller};

type Real = Arc<dyn AsyncUdpSocket>;

#[derive(Debug)]
pub(crate) struct LanSocket {
    real: RwLock<Option<Real>>,
    // Fixed for the socket's life, and read by quinn after the release too.
    transmit_segments: usize,
    receive_segments: usize,
    may_fragment: bool,
}

impl LanSocket {
    pub(crate) fn new(socket: std::net::UdpSocket) -> io::Result<LanSocket> {
        let real = TokioRuntime.wrap_udp_socket(socket)?;
        Ok(LanSocket {
            transmit_segments: real.max_transmit_segments(),
            receive_segments: real.max_receive_segments(),
            may_fragment: real.may_fragment(),
            real: RwLock::new(Some(real)),
        })
    }

    /// Closes the socket, whoever still holds the endpoint or a connection. The
    /// write lock waits for the one system call that may be running.
    pub(crate) fn release(&self) {
        let real = self
            .real
            .write()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .take();
        drop(real);
    }

    fn real(&self) -> RwLockReadGuard<'_, Option<Real>> {
        self.real
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}

fn released() -> io::Error {
    io::Error::new(io::ErrorKind::NotConnected, "the LAN socket is closed")
}

impl AsyncUdpSocket for LanSocket {
    fn create_io_poller(self: Arc<Self>) -> Pin<Box<dyn UdpPoller>> {
        Box::pin(LanPoller {
            socket: self,
            waiting: None,
        })
    }

    fn try_send(&self, transmit: &Transmit) -> io::Result<()> {
        match self.real().as_ref() {
            Some(real) => real.try_send(transmit),
            None => Err(released()),
        }
    }

    fn poll_recv(
        &self,
        cx: &mut Context,
        bufs: &mut [IoSliceMut<'_>],
        meta: &mut [RecvMeta],
    ) -> Poll<io::Result<usize>> {
        match self.real().as_ref() {
            Some(real) => real.poll_recv(cx, bufs, meta),
            // Nothing will ever come. Not an error: quinn's driver ends by itself
            // with its last handle, and an error would be logged as a fault.
            None => Poll::Pending,
        }
    }

    fn local_addr(&self) -> io::Result<SocketAddr> {
        match self.real().as_ref() {
            Some(real) => real.local_addr(),
            None => Err(released()),
        }
    }

    fn max_transmit_segments(&self) -> usize {
        self.transmit_segments
    }

    fn max_receive_segments(&self) -> usize {
        self.receive_segments
    }

    fn may_fragment(&self) -> bool {
        self.may_fragment
    }
}

/// One connection's "may I write". It holds the real socket only while it waits: a
/// connection somebody still has a handle on must not keep the port bound.
#[derive(Debug)]
struct LanPoller {
    socket: Arc<LanSocket>,
    waiting: Option<Pin<Box<dyn UdpPoller>>>,
}

impl UdpPoller for LanPoller {
    fn poll_writable(self: Pin<&mut Self>, cx: &mut Context) -> Poll<io::Result<()>> {
        let this = self.get_mut();
        if this.waiting.is_none() {
            match this.socket.real().as_ref() {
                Some(real) => this.waiting = Some(Arc::clone(real).create_io_poller()),
                None => return Poll::Ready(Err(released())),
            }
        }
        let answer = match this.waiting.as_mut() {
            Some(waiting) => waiting.as_mut().poll_writable(cx),
            None => return Poll::Ready(Err(released())),
        };
        if answer.is_ready() {
            this.waiting = None;
        }
        answer
    }
}
