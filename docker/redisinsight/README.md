# RedisInsight derived runtime

Pinned upstream3.10.0 amd64 image. The dependency lock updates four libraries; npm and yarn are build-only. The file-type backport preserves the MIT license in the original dependency and credits upstream commit319abf871b50ba2fa221b4a7050059f1ae096f4f. Its package version is deliberately unchanged, and the raw advisory remains visible. See docs/security/redis-runtime.md for scope and upgrade boundaries.

No Pointsman gateway code, accounting or streaming protocol is changed by this image. The UI is a developer administrator tool with a loopback-only port. Do not expose it publicly.
