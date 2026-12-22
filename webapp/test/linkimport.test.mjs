// The links the search box recognises. The server is the judge of what it reads
// (neezer/linkimport.py); `nz-core/src/links` holds the same page links in Rust.
import test from "node:test";
import assert from "node:assert/strict";
import { pageLink, playlistLink } from "../src/lib/linkimport.js";

test("a title, an artist or a show is a page; a list is an import; never both", () => {
  for (const url of [
    "https://www.deezer.com/track/3135556",
    "Écoute ça : https://www.deezer.com/fr/artist/27?utm_source=deezer !",
    "https://deezer.com/show/1235862",
    "https://open.spotify.com/intl-fr/track/11dFghVXANMlKmJXsNCbNl?si=abc",
    "spotify:track:37i9dQZF1DXcBWIGoYBM5M",
  ]) {
    assert.equal(pageLink(url), true, url);
    assert.equal(playlistLink(url), null, url);
  }
  for (const url of ["https://www.deezer.com/fr/playlist/1", "https://link.deezer.com/s/abc"]) {
    assert.equal(pageLink(url), false, url);
    assert.ok(playlistLink(url), url);
  }
});

test("words, other hosts and look-alikes are not page links", () => {
  for (const text of [
    "",
    null,
    "daft punk",
    "https://deezer.com.evil.example/track/1",
    "https://www.deezer.com/track/abc",
    "https://www.deezer.com/user/1",
    "https://open.spotify.com/track/short",
    "http://[bad",
  ])
    assert.equal(pageLink(text), false, String(text));
});
