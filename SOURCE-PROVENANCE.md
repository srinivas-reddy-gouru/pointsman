# Source provenance for public review

The release source snapshot is `a6b8953974ff08372d8605bf968c07cb7b1c92cb`. Its corresponding cleaned history commit is `b5005287e4d413423097e65139a66c83d8c78c7b`. History filtering changes commit identities and removes website implementation and private working records; it does not rerun qualification.

The final public-review tree uses that release's gateway, dashboard application and learner runtime code. Approved customer documentation and the separately validated guided installer are added. An explicit history-preservation merge retains independent development histories as ancestors without adopting their unreleased code into the final tree.

The original annotated `v1.0.0` tag stays in the private development repository, pointing to the original release snapshot. The cleaned repository is a separate repository: its proposed `v1.0.0` tag identifies the reviewed public source, customer documentation and guided installer. These are different tag objects and source commits. The public tag does not claim that the history rewrite or the added documentation was endurance-tested. Original qualification receipts and the complete old-to-new commit map remain in the private release records.

The source companions are being reconciled separately from the runtime images. The earlier companions included three internal dashboard documents; they must not be made public. Replacement companions use the cleaned source, omit those three documents and carry the two cleaned dashboard guides. All other 2,000 selected source/build-input files retain their original bytes and modes, including the runtime code, build recipes and dependency locks. Required third-party sources and licence material are retained. Replacement companion digests are supplied in the distribution manifest after verification; a companion digest is not a runtime image digest.

The original source revision may still appear in immutable image labels. Use the digest-pinned distribution manifest and this mapping to relate those labels to the cleaned history. Rewriting a label would change the image identity, so the runtime images are not rebuilt for this cleanup.

This is a local review candidate, not a publication receipt. The installer executable remains SHA-256 `df47a0ab3f0ee25eb2319f50842592c641ab5e2d4eca913efc2d2571ebf197de`. Existing image digests remain the artifact identities; a rewritten source hash does not replace them.
