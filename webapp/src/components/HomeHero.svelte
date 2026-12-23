<script context="module">
  // The settings stay as they were left while the app is open: the home is
  // rebuilt at every visit.
  let leftOpen = false;
</script>

<script>
  // The home's opening: the day's greeting, one question ("Quelle humeur ce
  // soir ?", by the hour), the six Flow notches in one tap, and everything else
  // the Flow can be told, folded in the same card (DESIGN §6). Full accent
  // because it is the one decision the home asks for; everything below is what that decision feeds.
  import { user, toasts } from "../lib/stores.js";
  import { startFlow, startStyles } from "../lib/flow.js";
  import { discoveryLevel, stepOf } from "../lib/discovery.js";
  import Icon from "./Icon.svelte";
  import EnergyPicker from "./EnergyPicker.svelte";
  import DiscoverySlider from "./DiscoverySlider.svelte";
  import StylePicker, { loadStyleRows } from "./StylePicker.svelte";
  // The card grows and shrinks around its settings (collapse, M10); the Flow
  // button's glyph is replaced in place (swap).
  import { collapse, swap } from "../lib/motion.js";

  // The greeting and the question follow the hour (the native home's
  // HomeGreeting.kt says the same words): « ce matin » at midnight read wrong.
  import { greeting, moodQuestion } from "../lib/greeting.js";
  const hour = new Date().getHours();
  $: weekday = new Date().toLocaleDateString("fr-FR", { weekday: "long" });
  $: who = $user?.name || "";
  $: hello = `${greeting(hour)}${who ? `, ${who}` : ""} · ${weekday}`;
  // The level and the styles are set once in a while, not on every visit: one
  // chip that says both and opens them (progressive disclosure, NN/g).
  let tuneOpen = leftOpen;
  $: leftOpen = tuneOpen;
  $: aim = [
    stepOf($discoveryLevel).name,
    $startStyles.length && $startStyles[0] + ($startStyles.length > 1 ? ` +${$startStyles.length - 1}` : ""),
  ].filter(Boolean).join(" · ");
  // The names are there before the card opens: it opens at its own height.
  loadStyleRows();

  let flowLoading = false;
  async function playFlow() {
    if (flowLoading) return;
    flowLoading = true;
    try {
      await startFlow();
    } catch {
      toasts.push("Le Flow ne répond pas, réessaie", "error");
    } finally {
      flowLoading = false;
    }
  }
</script>

<div class="hero-wrap">
  <section class="hero" aria-labelledby="hero-title">
    <svg class="rings" viewBox="0 0 360 360" aria-hidden="true">
      <g fill="none" stroke="currentColor" stroke-width="2">
        <circle cx="180" cy="180" r="170" />
        <circle cx="180" cy="180" r="140" />
        <circle cx="180" cy="180" r="110" />
        <circle cx="180" cy="180" r="80" />
        <circle cx="180" cy="180" r="50" />
      </g>
    </svg>
    <p class="hello">{hello}</p>
    <h1 id="hero-title">{moodQuestion(hour)}</h1>
    <EnergyPicker />
    <div class="foot">
      <div class="go">
        <button class="flow" on:click={playFlow} disabled={flowLoading}>
          {#if flowLoading}
            <span class="glyph spin" in:swap data-motion="status">
              <Icon name="refresh" size={15} />
            </span>
          {:else}
            <span class="glyph" in:swap>
              <Icon name="play" size={15} />
            </span>
          {/if}
          Lancer le Flow
        </button>
        <button
          class="tune"
          aria-expanded={tuneOpen}
          aria-controls="hero-steer"
          aria-label={`Réglages du Flow : ${aim}`}
          on:click={() => (tuneOpen = !tuneOpen)}
          title="Réglages du Flow"
        >
          <Icon name="sliders" size={13} /> <span class="aim">{aim}</span>
        </button>
      </div>
      {#if tuneOpen}
        <div class="steer" id="hero-steer" transition:collapse>
          <DiscoverySlider />
          <StylePicker />
        </div>
      {/if}
    </div>
  </section>
</div>

<style>
  .hero-wrap {
    container-type: inline-size;
  }
  .hero {
    position: relative;
    overflow: hidden;
    display: flex;
    flex-direction: column;
    gap: 20px;
    min-width: 0;
    padding: 32px;
    border-radius: 24px;
    background: var(--ac);
    color: var(--onac);
    --hero-ac: var(--ac);
    --hero-on: var(--onac);
  }
  .rings {
    position: absolute;
    right: -90px;
    top: -70px;
    width: 360px;
    height: 360px;
    opacity: 0.22;
    pointer-events: none;
  }
  .hello {
    position: relative;
    margin: 0;
    font-family: var(--font-mono);
    font-size: 12px;
    font-weight: 500;
    letter-spacing: 0.08em;
    text-transform: uppercase;
  }
  h1 {
    position: relative;
    max-width: 520px;
    margin: 0;
    font-family: var(--font-display);
    font-size: 44px;
    font-weight: 700;
    line-height: 1;
    letter-spacing: -0.03em;
  }
  .foot {
    position: relative;
    min-width: 0;
  }
  .go {
    display: flex;
    align-items: center;
    gap: 12px;
  }
  .flow {
    flex: none;
    display: inline-flex;
    align-items: center;
    gap: 8px;
    height: 48px;
    padding: 0 24px;
    border-radius: 24px;
    background: var(--onac);
    /* --onac is the ink in every theme; the colour that reads on it is the
       accent surface, not --ac-text (which is the same ink on Papier). */
    color: var(--ac);
    font-size: 15px;
    font-weight: 700;
    white-space: nowrap;
    transition:
      background-color var(--dur-instant) var(--ease-standard),
      opacity var(--dur-instant) var(--ease-standard);
  }
  /* The glyph is its own box so a `swap` can move it (a transform never
     applies to an inline box), and the loading one spins on ITSELF: an
     animation on a child would be the element the eco guard stops. */
  .glyph {
    display: inline-grid;
    place-items: center;
    flex: none;
    width: 15px;
    height: 15px;
  }
  .glyph.spin {
    animation: hero-spin 0.9s linear infinite;
  }
  @keyframes hero-spin {
    to {
      transform: rotate(360deg);
    }
  }
  .flow:hover:not(:disabled) {
    background: color-mix(in srgb, var(--onac) 88%, var(--ac));
  }
  .flow:disabled {
    opacity: 0.7;
  }
  /* The discovery level, on the hero's accent: the same outline language as
     the energy chips (--ac on --ac is invisible). */
  .tune {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    /* One line always: the longest aim is cut, a style picked never moves what
       is under the buttons. */
    min-width: 0;
    height: 34px;
    padding: 0 13px;
    border-radius: 999px;
    border: 1px solid var(--onac);
    background: none;
    color: var(--onac);
    font-size: 12.5px;
    font-weight: 600;
    white-space: nowrap;
    transition:
      background-color var(--dur-instant) var(--ease-standard),
      color var(--dur-instant) var(--ease-standard);
  }
  .tune:hover {
    background: color-mix(in srgb, var(--onac) 12%, transparent);
  }
  .tune[aria-expanded="true"] {
    background: var(--onac);
    color: var(--ac);
  }
  .tune:focus-visible {
    outline-color: var(--onac);
  }
  .aim {
    overflow: hidden;
    text-overflow: ellipsis;
  }
  /* The settings are drawn on the accent: the components inside keep their own
     rules and read the card's two colours instead of the page's. */
  .steer {
    display: flex;
    flex-direction: column;
    gap: 16px;
    min-width: 0;
    padding-top: 20px;
    --ac: var(--hero-on);
    --onac: var(--hero-ac);
    --ac-mark: var(--hero-on);
    --ac-text: var(--hero-on);
    --tx: var(--hero-on);
    --text: var(--hero-on);
    --dim: color-mix(in srgb, var(--hero-on) 78%, var(--hero-ac));
    --text-dim: var(--dim);
    --ln: color-mix(in srgb, var(--hero-on) 32%, transparent);
    --bg-hover: color-mix(in srgb, var(--hero-on) 24%, transparent);
    --s1: color-mix(in srgb, var(--hero-on) 7%, transparent);
    --s2: color-mix(in srgb, var(--hero-on) 13%, transparent);
    --bg-card: transparent;
  }
  .steer :global(.disc) {
    max-width: 520px;
    padding: 0;
  }
  @media (pointer: coarse) {
    .tune {
      height: 44px;
    }
  }
  /* The global ring is the accent, which is this panel's own surface. */
  .flow:focus-visible {
    outline-color: var(--onac);
  }
  @container (min-width: 860px) {
    h1 {
      font-size: 56px;
    }
  }
  @media (max-width: 640px) {
    .hero {
      padding: 24px 20px;
      gap: 16px;
    }
    h1 {
      font-size: 34px;
    }
    /* The row of styles runs to the card's edge: cut at the padding, it read as
       a chip broken in two. */
    .steer {
      margin-inline: -20px;
      padding-inline: 20px;
    }
    .steer :global(.chips) {
      margin-inline: -20px;
      padding-inline: 20px;
    }
    .go {
      gap: 8px;
    }
    .flow {
      padding: 0 20px;
    }
  }
</style>
