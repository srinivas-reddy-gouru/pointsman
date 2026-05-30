import { useQuery } from '@tanstack/react-query'
import { LineChart, Line, XAxis, YAxis, CartesianGrid, Tooltip, ResponsiveContainer } from 'recharts'

interface GatewayStats {
  requestsPerMin: number
  costPerHour: number
  cacheHitPercent: number
  p95LatencyMs: number
  errorRate: number
}

function StatCard({ label, value, unit }: { label: string; value: string | number; unit?: string }) {
  return (
    <div className="bg-slate-800 rounded-lg p-4 border border-slate-700">
      <p className="text-slate-400 text-sm">{label}</p>
      <p className="text-2xl font-bold text-white mt-1">
        {value}
        {unit && <span className="text-slate-400 text-sm ml-1">{unit}</span>}
      </p>
    </div>
  )
}

export default function Overview() {
  const { data: stats } = useQuery<GatewayStats>({
    queryKey: ['gateway-stats'],
    queryFn: async () => {
      // Week 2+: replace with real API call to /api/actuator/metrics
      return {
        requestsPerMin: 0,
        costPerHour: 0,
        cacheHitPercent: 0,
        p95LatencyMs: 0,
        errorRate: 0,
      }
    },
  })

  const placeholderData = Array.from({ length: 12 }, (_, i) => ({
    time: `${i * 5}m ago`,
    requests: 0,
    cost: 0,
  }))

  return (
    <div className="space-y-6">
      <h2 className="text-xl font-semibold text-white">Overview</h2>

      <div className="grid grid-cols-2 md:grid-cols-5 gap-4">
        <StatCard label="Requests/min" value={stats?.requestsPerMin ?? '—'} />
        <StatCard label="Cost/hour" value={stats ? `$${stats.costPerHour.toFixed(4)}` : '—'} />
        <StatCard label="Cache hit rate" value={stats ? `${stats.cacheHitPercent.toFixed(1)}%` : '—'} />
        <StatCard label="p95 latency" value={stats?.p95LatencyMs ?? '—'} unit="ms" />
        <StatCard label="Error rate" value={stats ? `${stats.errorRate.toFixed(2)}%` : '—'} />
      </div>

      <div className="bg-slate-800 rounded-lg p-4 border border-slate-700">
        <h3 className="text-slate-300 text-sm font-medium mb-4">Requests over time</h3>
        <ResponsiveContainer width="100%" height={200}>
          <LineChart data={placeholderData}>
            <CartesianGrid strokeDasharray="3 3" stroke="#334155" />
            <XAxis dataKey="time" stroke="#64748b" tick={{ fontSize: 11 }} />
            <YAxis stroke="#64748b" tick={{ fontSize: 11 }} />
            <Tooltip contentStyle={{ background: '#1e293b', border: '1px solid #334155' }} />
            <Line type="monotone" dataKey="requests" stroke="#6366f1" strokeWidth={2} dot={false} />
          </LineChart>
        </ResponsiveContainer>
        <p className="text-slate-500 text-xs mt-2 text-center">
          Live data available after Week 2 (gateway proxy implementation)
        </p>
      </div>
    </div>
  )
}
