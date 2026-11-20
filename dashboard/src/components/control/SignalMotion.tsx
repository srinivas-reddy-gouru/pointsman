import { Pause, Play } from "lucide-react";

/** CSS also disables signal motion for prefers-reduced-motion. No timers or network work. */
export function SignalMotion({ playing, onChange }: { playing: boolean; onChange: (playing: boolean) => void }) {
  const Icon = playing ? Pause : Play;
  return <button type="button" className="signal-motion-control" aria-pressed={playing}
    aria-label={playing ? "Pause signal animation" : "Play signal animation"} onClick={() => onChange(!playing)}>
    <Icon aria-hidden size={13} /><span>{playing ? "Pause motion" : "Play motion"}</span>
  </button>;
}
