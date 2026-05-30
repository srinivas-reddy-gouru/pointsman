import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import Overview from './pages/Overview'

const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      refetchInterval: 5000,
      staleTime: 4000,
    },
  },
})

function App() {
  return (
    <QueryClientProvider client={queryClient}>
      <div className="min-h-screen bg-slate-900 text-slate-100">
        <nav className="border-b border-slate-700 px-6 py-4">
          <h1 className="text-lg font-semibold text-white">
            Intelligent LLM Gateway
          </h1>
        </nav>
        <main className="p-6">
          <Overview />
        </main>
      </div>
    </QueryClientProvider>
  )
}

export default App
