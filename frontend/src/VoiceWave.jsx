import './voice-wave.css';

/**
 * The agent's presence: five coloured waves running through each other (owner, 21 Nov 2026: "some other
 * interesting wave, multicolour" in place of the blue dot). Still and low while nothing is happening, flowing while
 * the agent is in the conversation, and taller the louder whoever is speaking - `level` is 0 to 1.
 *
 * Each wave is one sine path drawn a little wider than the box and slid left by exactly one of its own wavelengths,
 * forever, so the loop has no seam. `tone`: "dark" for the service agent's own dark page, "light" on a white surface
 * (the Call customer dialog), where the colours are laid over each other as ink. The colours are told apart by their own rhythm and height too, not by hue alone.
 */
const WIDTH = 240;
const MID = 40;
const WAVES = [
  { color: '#4f9be0', period: 120, amp: 26, seconds: 2.6, shift: 0 },
  { color: '#a78bfa', period: 80, amp: 18, seconds: 1.9, shift: 20 },
  { color: '#f472b6', period: 160, amp: 30, seconds: 3.4, shift: 60 },
  { color: '#2dd4bf', period: 96, amp: 14, seconds: 2.2, shift: 36 },
  { color: '#fbbf24', period: 60, amp: 9, seconds: 1.5, shift: 10 },
];

/** A sine line from x = -shift to past the right edge plus one wavelength, as quadratic curves. */
function path({ period, amp, shift }) {
  const half = period / 2;
  let d = `M${-shift} ${MID}`;
  let up = true;
  for (let x = -shift; x < WIDTH + period; x += half) {
    d += ` Q${x + half / 2} ${up ? MID - amp : MID + amp} ${x + half} ${MID}`;
    up = !up;
  }
  return d;
}

export default function VoiceWave({ level = 0, live = false, size = 'large', tone = 'dark' }) {
  return (
    <span className={`sa-voicewave sa-voicewave-${size} sa-voicewave-${tone}${live ? ' sa-voicewave-live' : ''}`} style={{ '--sa-level': Number(level).toFixed(2) }} aria-hidden="true">
      <svg viewBox={`0 0 ${WIDTH} ${MID * 2}`} preserveAspectRatio="none" focusable="false">
        <g className="sa-voicewave-swell">
          {WAVES.map((w) => (
            <path key={w.color} d={path(w)} stroke={w.color} className="sa-voicewave-line"
                  style={{ '--sa-slide': `${-w.period}px`, '--sa-seconds': `${w.seconds}s` }} />
          ))}
        </g>
      </svg>
    </span>
  );
}
