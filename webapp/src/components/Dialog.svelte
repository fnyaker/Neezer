<script>
  // The one in-app confirm/prompt (lib/dialog.js). Role alertdialog, modal:
  // focus moves in, Tab stays in, Échap or a tap on the veil cancels, and focus
  // goes back to what had it (WAI-ARIA APG dialog pattern).
  import { tick } from "svelte";
  import { dialogRequest, settleDialog } from "../lib/dialog.js";
  import { dialog, veil } from "../lib/motion.js";
  import { toBody } from "../lib/portal.js";

  let box;
  let cancelEl;
  let confirmEl;
  let field;
  let text = "";
  let opener = null;
  let shown = null;

  $: req = $dialogRequest;
  $: if (req !== shown) open(req);

  async function open(next) {
    shown = next;
    if (!next) return;
    if (!opener) opener = document.activeElement;
    text = next.kind === "prompt" ? String(next.value || "") : "";
    await tick();
    if (next.kind === "prompt") {
      field?.focus();
      field?.select();
    } else if (next.danger) cancelEl?.focus();
    else confirmEl?.focus();
  }

  function finish(value) {
    const back = opener;
    opener = null;
    settleDialog(value);
    // The next queued request keeps the focus inside; only the last one
    // gives it back.
    tick().then(() => {
      if (!$dialogRequest && back && document.contains(back)) back.focus?.({ preventScroll: true });
    });
  }
  const cancel = () => finish(req.kind === "prompt" ? null : false);
  function accept() {
    if (req.kind === "prompt") {
      const value = text.trim();
      if (!value) return;
      finish(value);
    } else finish(true);
  }

  function onKey(event) {
    if (!req) return;
    if (event.key === "Escape") {
      event.preventDefault();
      event.stopPropagation();
      cancel();
    } else if (event.key === "Tab") {
      const focusable = [...box.querySelectorAll("button:not([disabled]), input:not([disabled])")];
      if (!focusable.length) return;
      const first = focusable[0];
      const last = focusable[focusable.length - 1];
      if (event.shiftKey && document.activeElement === first) {
        event.preventDefault();
        last.focus();
      } else if (!event.shiftKey && document.activeElement === last) {
        event.preventDefault();
        first.focus();
      }
    }
  }
</script>

<svelte:window on:keydown|capture={onKey} />

{#if req}
  <!-- svelte-ignore a11y-click-events-have-key-events a11y-no-static-element-interactions -->
  <div class="veil" use:toBody transition:veil={{ for: "dialog" }} on:click|self={cancel}>
    <div
      class="box"
      role="alertdialog"
      aria-modal="true"
      aria-labelledby="nz-dialog-title"
      aria-describedby={req.message ? "nz-dialog-body" : undefined}
      bind:this={box}
      transition:dialog
    >
      <h2 id="nz-dialog-title">{req.title}</h2>
      {#if req.message}<p id="nz-dialog-body" class="body">{req.message}</p>{/if}
      {#if req.kind === "prompt"}
        <form on:submit|preventDefault={accept}>
          <input
            bind:this={field}
            bind:value={text}
            aria-label={req.label || req.title}
            placeholder={req.placeholder}
            maxlength={req.maxlength}
            autocomplete="off"
            spellcheck="false"
          />
        </form>
      {/if}
      <div class="actions">
        <button class="btn btn-ghost" bind:this={cancelEl} on:click={cancel}>{req.cancel}</button>
        <button
          class="btn btn-primary"
          class:danger={req.danger}
          bind:this={confirmEl}
          disabled={req.kind === "prompt" && !text.trim()}
          on:click={accept}>{req.confirm}</button
        >
      </div>
    </div>
  </div>
{/if}

<style>
  .veil {
    position: fixed;
    inset: 0;
    z-index: 1200;
    display: grid;
    place-items: center;
    padding: 20px;
    background: color-mix(in srgb, var(--onac) 60%, transparent);
    overscroll-behavior: contain;
    touch-action: none;
  }
  .box {
    width: min(420px, 100%);
    box-sizing: border-box;
    padding: 24px;
    border: 1px solid var(--ln);
    border-radius: 24px;
    background: var(--s1);
    color: var(--tx);
    box-shadow: 0 24px 64px color-mix(in srgb, var(--onac) 45%, transparent);
    touch-action: auto;
  }
  h2 {
    margin: 0;
    font-family: var(--font-display);
    font-size: 21px;
    font-weight: 700;
    letter-spacing: -0.02em;
    line-height: 1.15;
    overflow-wrap: anywhere;
  }
  .body {
    margin: 10px 0 0;
    color: var(--dim);
    font-size: 14px;
    line-height: 1.55;
    overflow-wrap: anywhere;
  }
  form {
    margin: 16px 0 0;
  }
  input {
    width: 100%;
    height: 48px;
    box-sizing: border-box;
    padding: 0 14px;
    border: 1px solid var(--ln);
    border-radius: 12px;
    background: var(--bg);
    color: var(--tx);
    font: inherit;
    font-size: 15px;
  }
  input:focus-visible {
    outline: none;
    border-color: var(--ac-text);
  }
  .actions {
    display: flex;
    justify-content: flex-end;
    gap: 8px;
    margin-top: 22px;
  }
  .actions .btn {
    height: 44px;
  }
  /* What cannot be taken back is not the colour of « Lire »: Remplacer's red. */
  .actions .danger {
    background: #c92a2f;
    color: #fff;
  }
  @media (max-width: 640px) {
    .veil {
      align-items: end;
      padding: 0;
    }
    .box {
      width: 100%;
      border-radius: 24px 24px 0 0;
      padding: 22px 20px calc(20px + env(safe-area-inset-bottom));
    }
    .actions .btn {
      flex: 1;
    }
  }
</style>
