# PostgreSQL runtime security and upgrades

The standard and minimal Compose profiles build PostgreSQL from `docker/postgres.Dockerfile`. It uses the official PostgreSQL 16.16 Alpine image pinned by digest and applies Alpine package updates. It retains the upstream entrypoint, UID 70, data path and PostgreSQL durability defaults. The database remains private in the standard profile; the minimal development profile retains its loopback-only port.

The November 20 security trial image is `sha256:1ede00fe8b00e04f1e3fe97fe3f1d6e99754bb25f56ef15405066e56419cd1e5`. Package versions from later builds can change: a source rebuild is not automatically the tested image. Release tooling must use the recorded artifact digest and rerun the applicable checks for replacements.

Two fresh-fixture sequences checked 16.15-to16.16 reopening, exact decimal accounting values, uniqueness/foreign-key constraints, rollback, password rejection, reader permissions and logical dump/restore. They do not replace an operator's backup of their own database. Keep the pre-upgrade backup until deployment and restore checks pass; do not point an older image at a database written by a newer image as a rollback shortcut.

Paired scans of this artifact report no Alpine OS-package vulnerabilities in the recorded database snapshot. They still report 61 Go-module occurrences in the upstream gosu startup helper. An exact Linux-amd64 binary review found none of the affected symbols, covered all 61 advisory IDs, and used a known vulnerable binary as a positive control. These findings are retained with `not_affected / vulnerable_code_not_present` dispositions for that helper hash only; this is not a blanket exception for Go, PostgreSQL, other architectures or later builds. The helper hash is `b1892636c281590f34bc63c1118f058cd9de66c4ea463772e3909672d8b302ac`.

The vendor explains its applicability policy in [gosu security guidance](https://github.com/tianon/gosu/security). [Go's vulnerability tool documentation](https://pkg.go.dev/golang.org/x/vuln/cmd/govulncheck) describes symbol-based binary analysis and its limits. No historical database fixture was upgraded during these checks.

These bounded checks are separate from endurance qualification. Other gateway/infrastructure security findings and the final release decision remain open.
