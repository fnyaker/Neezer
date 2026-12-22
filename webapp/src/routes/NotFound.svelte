<script>
  // The router's last resort (`"*"` in App.svelte): an address no screen
  // answers. Before it, the page between the bars was simply empty.
  import { push } from "svelte-spa-router";
  import Icon from "../components/Icon.svelte";
</script>

<div class="nf">
  <span class="icon" aria-hidden="true"><Icon name="search" size={28} /></span>
  <h1>Page introuvable</h1>
  <button class="btn btn-primary" on:click={() => push("/")}><Icon name="home" size={16} /> Accueil</button>
</div>

<style>
  .nf {
    margin: 12vh auto 0;
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 16px;
    text-align: center;
  }
  .icon {
    display: grid;
    place-items: center;
    width: 64px;
    height: 64px;
    border-radius: 50%;
    background: var(--s2);
    color: var(--dim);
  }
  h1 {
    margin: 0;
    font-family: var(--font-display);
    font-size: 1.35rem;
    font-weight: 700;
  }
</style>
