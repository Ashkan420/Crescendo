# elyx/ — the Phase 164 archive tree

The Elyx (`.elyx`) archive's source tree — this folder's contents (plus the
built assets) are zipped at the archive root to become
`buildhost/crescendo-dev.elyx`. `assets/` is NOT tracked: the packer
(`buildhost/pack_elyx.py`) assembles it at build time from `buildhost/`
(`classes.dex`, `fonts/`, `payloads/`, `preview/`) — same bytes the legacy
`pack_plugin.py` inlines as base64.

- `refmap.yml` — the archive map: metainfo / main / assets.
- `metainfo.yml` — the dunders' new home. `__build__` is not an allowed
  metainfo key; it lives in `main.py` only.
- `main.py` — GENERATED from `../plugin.py` by `buildhost/make_elyx_main.py`
  (the body byte-identical; the header, `on_plugin_load` and the three
  `ship_*` methods replaced to read `assets/` instead of base64 constants,
  plus the `migrate_elyx_id` one-time settings copy — the Elyx id regex has
  no hyphen, so the dev id is `crescendo_dev` and the old `crescendo-dev`
  store is migrated once and deleted). Regenerate after every `plugin.py`
  edit; do not hand-edit.
- The legacy chain (`../plugin.py` + `buildhost/pack_plugin.py` + the
  `.plugin` artifacts) stays untouched until the first Elyx stable ships —
  that is the rollback path.
