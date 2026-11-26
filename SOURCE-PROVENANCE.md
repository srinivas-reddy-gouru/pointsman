# Source provenance for public review

The release source snapshot is `a6b8953974ff08372d8605bf968c07cb7b1c92cb`. Its corresponding cleaned history commit is `b5005287e4d413423097e65139a66c83d8c78c7b`. History filtering changes commit identities and removes website implementation and private working records; it does not rerun qualification.

The final public-review tree uses that release's gateway, dashboard application and learner runtime code. Approved customer documentation and the separately validated guided installer are added. An explicit history-preservation merge retains independent development histories as ancestors without adopting their unreleased code into the final tree.

The original annotated `v1.0.0` tag has not been moved. The public-review copy has no tags: release-tag placement and registry/release metadata must be reconciled before publication. Original qualification receipts and the complete old-to-new commit map remain in the private release records.

This is a local review candidate, not a publication receipt. The installer executable remains SHA-256 `df47a0ab3f0ee25eb2319f50842592c641ab5e2d4eca913efc2d2571ebf197de`. Existing image digests remain the artifact identities; a rewritten source hash does not replace them.
