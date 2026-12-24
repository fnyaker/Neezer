# Parité web ↔ natif, sur le fil — carte de chantier

**Le web est la référence.** L'app native doit envoyer au serveur les mêmes requêtes que le SPA pour
la même action : même méthode, même route, mêmes paramètres, mêmes clés de corps, mêmes en-têtes
qui comptent (`X-NS-Background`, `If-None-Match`, `Range`), dans le même ordre. Là où le web a
lui-même un défaut, on corrige les deux. Ce dossier vit le temps du chantier
([règles du ménage](../README.md)) : il est supprimé quand chaque ligne est prouvée, et ce qui doit
survivre passe dans `docs/agents/`.

## Comment une ligne est prouvée

Par un **contrat de fil**, jamais par une lecture de code :

1. `node webapp/test/wire/run.mjs --update --only <zone>/<action>` pilote le vrai SPA (un clic, un
   nom tapé) contre `tools/perf_api.py --serve --request-log`, et écrit ce que le SERVEUR a reçu
   dans `webapp/test/wire/contracts/<zone>/<action>.json` (`tools/wirelog.py` : méthode, route,
   requête aux secrets masqués, clés du corps, en-têtes qui comptent, statut).
2. `nz-core/tests/wire_<zone>.rs` fait la même action par le cœur Rust contre le même banc, la même
   graine, et `Bench::assert_wire(mark, "<zone>/<action>")` compare les lignes normalisées (ids →
   `{id}`, dans le chemin seulement pour les nombres : `offset=100` reste lisible).
3. La CI rejoue les deux moitiés : `webapp.yaml` vérifie que le SPA envoie encore le contrat,
   `mobile.yaml` (`cargo test --workspace`) que le natif l'envoie aussi.

Le premier contrat, `playlists/create`, a échoué dès sa première exécution : le natif ne revalidait
pas `/me/playlists` (`If-None-Match` absent). C'est corrigé dans le lot 0.

## Les inventaires

Huit relevés par lecture de code (2026-12-21), une ligne par action : **SAME**, **DIFFERENT**,
**MISSING** (le natif ne l'a pas), **NATIVE-ONLY**, **UNSURE**. Une ligne SAME n'est pas prouvée
tant qu'aucun contrat ne la couvre.

| Zone | Fichier | À retenir |
|---|---|---|
| Playlists | [01-playlists.md](01-playlists.md) | relecture `/me/playlists` après écriture, `version` périmée (409), ordre des dossiers non temporisé |
| Bibliothèque, hors ligne | [02-library-offline.md](02-library-offline.md) | trois écarts gardés : épisodes d'un podcast lus d'abord en entier, attentes de reprise, file reprise après un redémarrage |
| Recherche, accueil | [03-search-browse-home.md](03-search-browse-home.md) | écarts gardés : page d'artiste et sorties lues en moins de demandes ; délai de recherche 250 / 280 ms, minimum 2 caractères (web 1) |
| Lecture, file | [04-playback.md](04-playback.md) | écarts gardés : qualité Auto, attentes sans réseau, paroles lues seulement lecteur ouvert ; restent les qualités Opus 256/192 |
| Podcasts | [05-podcasts.md](05-podcasts.md) | `GET /podcast/progress` jamais appelé, `/transcribe/settings` lu par les non-admins |
| Actions sur un titre | [06-track-actions.md](06-track-actions.md) | remplacer : `candidate.id` Deezer au lieu de l'uuid, pas de relecture `/me/favorite-ids` |
| Réglages, compte | [07-settings-account.md](07-settings-account.md) | relectures après écriture là où le web adopte la réponse, pas de veille de santé Deezer |
| Fête, télécommande, divers | [08-party-remote-misc.md](08-party-remote-misc.md) | battement de la fête : le corps complet avec `"track":null` efface le titre chez les invités |

## Ce que le lot 0 (transport) a réglé pour toutes les zones

La section 0 de chaque inventaire décrit le transport d'AVANT ce lot. Depuis :

- **Revalidation du navigateur** : `Api::get` et `Api::bytes` envoient le dernier `ETag` d'une
  réponse `no-cache` en `If-None-Match`, et un `304` rend le corps gardé (`validators.rs`).
- **Délais du SPA** : en-têtes d'un GET 30 s (120 s sur les routes `SLOW_GET`), aucun pour une
  mutation, corps non chronométré tant que les octets arrivent (abandon après 30 s de silence) ; un
  délai écoulé n'est pas redemandé. L'ancien 12 s sur en-têtes ET corps coupait une grosse page sur
  un lien lent et toute mutation longue.
- **Quatre essais** pour un GET (`attempt < 3`), comme le web.
- **Pas de corps `{}`** sur les 22 DELETE et POST où le web n'en envoie aucun.

Restent pour les lots de zone (un contrat par action, puis la correction) : la voie `Bulk` et son
`X-NS-Background` sur des actions que le web envoie au premier plan (et l'inverse : un envoi de
fichiers en masse qui devrait céder la place, règle 1 — défaut du web). La copie servie après 8 s
(`GET_PATIENCE`), la connexion de 10 s demandée une fois, la relecture derrière une copie servie hors
ligne et le portail captif sont réglés dans `nz-api` ; une requête de fond refusée « occupé » est
redemandée une fois, au `Retry-After` du serveur (choix natif gardé).

## Ordre des lots

0. Transport et banc de contrats (ce lot).
1. Playlists → 2. Actions sur un titre → 3. Lecture et file → 4. Bibliothèque et hors ligne →
5. Recherche et accueil → 6. Podcasts → 7. Réglages et compte → 8. Fête, télécommande, divers.

Chaque lot : un contrat par action de l'inventaire, l'écart corrigé du côté fautif (ou des deux),
l'inventaire mis à jour, et la ligne retirée quand elle est prouvée.
