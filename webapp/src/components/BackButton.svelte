<script>
  // "Back" for detail pages (album / artist / playlist / show…): mounted by the
  // TopBar, so it sits in the shell's flow instead of floating over the page.
  // Hash routing keeps real browser history, so history.back() does the right
  // thing; if there's nothing to go back to (deep link / first load), fall back
  // to Home.
  //
  // Only on detail pages (the ones you reach by tapping into something and from
  // which there's no nav entry to get back). Top-level routes stay clean — they
  // are one tap away in the nav, and a back arrow there would have nowhere to
  // go but Home, where you already are.
  import { onDestroy } from "svelte";
  import { push } from "svelte-spa-router";
  import { canGoBack } from "../lib/nav.js";
  import { location } from "../lib/router.js";
  import { DUR, fade } from "../lib/motion.js";
  import { isMobile, onMobileChange } from "../lib/viewport.js";
  import Icon from "./Icon.svelte";

  function back() {
    if (canGoBack()) window.history.back();
    else push("/");
  }

  const DETAIL = ["/album/", "/artist/", "/playlist/", "/podcast/", "/credits/", "/releases/", "/import", "/recap", "/genres"];
  // Nouveautés has its entry in the desktop's sidebar and none on a phone.
  let phone = isMobile();
  onDestroy(onMobileChange((m) => (phone = m)));
  $: show = DETAIL.some((p) => $location.startsWith(p)) || (phone && $location === "/releases");
</script>

{#if show}
  <!-- S11: the button fades in and out (140 ms each way, opacity only) instead
       of popping. Svelte keeps the box in the flow for the whole outro, so the
       search field beside it does not jump while the arrow is still visible. -->
  <button class="back" on:click={back} aria-label="Retour" title="Retour" transition:fade={{ duration: DUR.fast, out: DUR.fast }}>
    <Icon name="chevronLeft" size={18} />
  </button>
{/if}

<style>
  .back {
    width: 36px;
    height: 36px;
    flex: none;
    display: grid;
    place-items: center;
    border-radius: 50%;
    border: 1px solid var(--ln);
    background: var(--s1);
    color: var(--tx);
  }
  .back:hover {
    background: var(--s2);
  }
  /* §10: a target is 44 px under a finger. */
  @media (pointer: coarse) {
    .back {
      width: 44px;
      height: 44px;
      min-width: 44px;
      min-height: 44px;
    }
  }
</style>
