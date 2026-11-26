# Redis runtime and upgrade boundaries

The measured replacement pair uses Redis7.4.12 for durable counters and Redis8.10.3 with bundled modules for semantic caching. Both images use pinned official amd64 manifests plus Alpine package updates. They preserve the gateway's journal, PostgreSQL accounting, noeviction counter policy and fail-closed budget behavior. Dockerfiles do not alter Redis source or its Lua behavior. Rebuilding with new package repositories creates a new artifact that must be scanned and tested; source pins do not imply bit-reproducible package updates.

## Upgrade and recovery

Only the controlled upgrade fixtures have run. Before a real migration, stop writers, save Redis data, stop Redis, and back up the complete configured persistence directory, including the multi-part AOF manifest and files. Preserve ACL files and ownership. Validate the copy before starting the new version. Never point an old Redis server at a directory written by Redis8; restore the untouched old backup for rollback. Historical qualification databases are not migration fixtures.

The counter process changes from the old image's root invocation to the official nonroot entrypoint (UID999). Bind mounts and ACLs must be readable by that process; do not grant broad permissions. Cache and counter stores remain private to the Compose network; the developer overlay binds any host access to127.0.0.1 only. One shared Redis is still a dependency failure domain; two gateway replicas alone do not make storage HA.

## RedisInsight preservation

Redis8's server image does not bundle RedisInsight. The developer and minimal Compose profiles include a separate RedisInsight3.10.0 derived image. Its native port5540 maps to the existing loopback host port8001. Saved connections live in redisinsight_data, separate from cache data. It is an unauthenticated administrator tool: do not publish it on a public interface. The service runs as UID1000 and preconfigures the cache connection. Startup analytics events are disabled. Other optional telemetry follows the tool's own consent settings; do not treat this setting as a network egress control.

The derived image updates Alpine packages, omits global npm/yarn build tools, and pins updated Babel runtime, qs, glob and minimatch dependencies in its own lockfile. Node starts the application directly. For file-type, the image backports upstream commit319abf871b50ba2fa221b4a7050059f1ae096f4f's ASF non-progress guard without replacing the vendor's CommonJS API. The build checks the original file hash, reproduces the old hang with a two-second bound, and tests the repaired parser twice. The installed receipt is /opt/pointsman-security/file-type-backport.json. The package still identifies as16.5.4: preserve the scanner finding and evaluate it using the exact backport evidence, rather than suppressing it or changing the version to hide it.

RedisInsight discovers the preconfigured cache after its onboarding flow. Operators choose the vendor terms and telemetry settings in that UI; Compose does not auto-accept terms. License notices remain in every dependency. The replacement glob/minimatch APIs must pass the same saved-connection and SQLite restore tests before an artifact is adopted. Current validation is tracked in the release work report; there is no universal vulnerability-free claim.

## License and scan scope

Pointsman's license does not relicense its infrastructure. Redis7.4 offers RSALv2/SSPLv1; Redis8 additionally offers AGPLv3. Preserve all vendor notices and the version-specific license files. This record describes the available licenses, not a blanket legal compliance finding or a decision to distribute modified Redis source.

Two zero-finding OS/binary scans are evidence for their recorded database and image hashes, not proof against unknown defects. Redis server and module versions, vendor release notes and behavior are reviewed separately. New formats, commands, client libraries and licensing must not be treated as a drop-in base-OS update.

Sources: https://redis.io/docs/latest/operate/oss_and_stack/install/upgrade/standalone/ ; https://redis.io/legal/licenses/ ; https://redis.io/docs/latest/operate/redisinsight/install/install-on-docker/
