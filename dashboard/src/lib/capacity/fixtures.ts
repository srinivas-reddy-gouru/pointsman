/** Synthetic, deliberately NOT a copy of qualification evidence. */
export function fixtureInput(now = '2026-11-19T15:00:00Z') {
  return { schemaVersion: 1 as const,
    readiness: { observedAt: now, sections: [
      { title: 'Journal and admission', values: { enabled: true, intakeMaxInFlight: 384, ioConcurrency: 48, maxEntries: 10000, admissionWaitMs: 6000, admissionMaxWaiters: 256, queued: 0, admissionWaiters: 0 } },
      { title: 'Streaming limits', values: { firstEventMs: 10000, idleMs: 45000, totalSseMs: 300000 } },
      { title: 'Budget stores', values: { failureMode: 'DENY', passing: true, stale: false, configuredEndpointsDiffer: true } },
      { title: 'Tokenizer admission', values: { mode: 'estimate', activeCapacity: 2, waitingCapacity: 16, waitMs: 25 } },
    ] },
    hardware: { scope: 'gateway-container' as const, platform: 'linux', cpuLimit: 8, memoryLimitBytes: 2684354560, availableDiskBytes: 100e9, observedAt: now },
    workload: { targetRps: 50, classes: [{ name: 'Sync', share: 0.8, meanGatewayHoldSeconds: 0.5 }, { name: 'Stream', share: 0.2, meanGatewayHoldSeconds: 10 }], desiredFirstTokenMs: 2000, desiredSyncCompletionMs: 3000 },
    fleet: { maxReplicas: 3, rolloutSurge: 1, processesPerReplica: 1, poolPerProcess: 20, dbMaxConnections: 100, otherConnections: 5, reserveConnections: 10 },
  };
}
