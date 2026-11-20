-- control_version - a single-row counter bumped in the SAME transaction as any control-plane write
-- (limit rules, policy values, guardrail settings, guardrail tenant settings): the registry_version
-- shape applied to the four snapshots that until now reloaded only on the instance that took the
-- write (multi-instance slice A, finding M-1). Every instance's ControlPlaneSnapshots carries the
-- version it last reflected; ControlReconciler compares it with this row every minute as the
-- missed-message backstop behind the control.changed channel.
CREATE TABLE control_version (
    id      INT PRIMARY KEY DEFAULT 1 CHECK (id = 1),
    version BIGINT NOT NULL DEFAULT 0
);

INSERT INTO control_version (id, version) VALUES (1, 0);
