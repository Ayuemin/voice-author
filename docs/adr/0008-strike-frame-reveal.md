# ADR-0008 — Strike-frame reveal invalidation in Compose

Accepted 2026-11-28. Fixes a real visual defect found by frame evidence, not by counters.

## Problem

`BasicTextField` caches the `VisualTransformation` instance. A transformation lambda that captured a mutable Compose state holder (`revealed`) was not recomputed when that holder changed, so queued speech glyphs stayed transparent for the whole animation and appeared only at the end. A numeric test that compared animation head/target coordinates passed while no character was visible.

## Decision

Presentation values that affect the transformation are captured as immutable primitives (`revealBoundary`, `maskQueued`, segment styling snapshot) and the `VisualTransformation` is created with `remember(...)` keyed by them. Masking applies only to committed append text; IME composing is never masked, and the reveal boundary advances in the same frame as the hammer contact.

## Verification rule

Any regression test for the mechanism must assert the rendered outcome: the transformed layout's span style for the struck grapheme must be non-transparent at the contact frame (`StrikeSample.visibleAtContact`), plus real screenshot/video evidence. Head/target coordinate equality alone is not sufficient evidence of a working reveal.
