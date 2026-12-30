# EGM-lite checklist: icon refresh

> **BLUF:** White-background cloud launcher icon and Material Symbols Rounded inside the
> app. Visual change only; no upload, scan or Free up behaviour changes.

Approved on 2026-12-30 from a side-by-side comparison of three launcher drafts and the
in-app set.

- [x] `tools/make-icon.py`: rounder, larger cloud with a teal gradient on white. The arrow
      stays a cut-out, so one drawable serves both the colour and the themed
      (monochrome) layers. Regenerate the drawable and `docs/icon.svg`.
- [x] `launcher_background` becomes white.
- [x] Replace the in-app icons with Material Symbols Rounded (weight 400, 24 dp), keeping
      the resource names.
- [x] Bottom navigation: filled icon when selected (Backup, Storage, Settings). Google's
      history symbol has no separate filled form, so Activity keeps one drawable.
- [x] Credit Material Symbols in `THIRD_PARTY_NOTICES.md`.
- [x] 88 unit tests, 32 instrumentation tests on the unsigned emulator, light and dark
      screenshots.
- [x] Independent review of the diff: stale design-system text, missing in-app license and
      the unused `ic_cloud.xml` fixed. Website screenshots still show the old icons; retake
      them at release.
