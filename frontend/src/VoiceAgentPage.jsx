import { useCallback, useEffect, useRef, useState } from 'react';
import { content as t, fill } from './content.js';
import { askMicrophone, joinVoice } from './voice.js';
import VoiceWave from './VoiceWave.jsx';
import ToolCard from './ToolCard.jsx';

export const TRANSCRIPT_MS = 2000;
export const CARDS_MS = 1000;
const MIC = (
  <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
    <rect x="9" y="3" width="6" height="11" rx="3" /><path d="M5 11a7 7 0 0 0 14 0" /><path d="M12 18v3" />
  </svg>
);
const MIC_OFF = (
  <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
    <path d="M9 9v2a3 3 0 0 0 5 2.2" /><path d="M15 9.5V6a3 3 0 0 0-5.7-1.3" /><path d="M5 11a7 7 0 0 0 11.5 5.4" /><path d="M19 11a7 7 0 0 1-.6 2.8" /><path d="M12 18v3" /><path d="m3 3 18 18" />
  </svg>
);

/** One call to the backend; a refusal's own words become the error's message. */
async function api(path, method = 'GET') {
  const res = await fetch(path, { method });
  if (res.status === 204) return null;
  const body = await res.json().catch(() => null);
  if (!res.ok) {
    const e = new Error(body?.message || '');
    e.status = res.status;
    throw e;
  }
  return body;
}

/**
 * The whole page: a dark chat thread. What the person and the agent say runs down one centred column, and the
 * voice lives in a bar at the bottom where a chat would have its message box.
 *
 * phase: idle → starting → live → ending → ended. While live the conversation is read every two seconds; that
 * stops the moment it ends or the page is left, and leaving the page ends the agent on the server too.
 */
export default function VoiceAgentPage() {
  const [phase, setPhase] = useState('idle');
  const [error, setError] = useState('');
  const [lines, setLines] = useState([]);
  const [agentHere, setAgentHere] = useState(false);
  const [levels, setLevels] = useState({ agent: 0, you: 0 });
  const [muted, setMuted] = useState(false);
  const [cards, setCards] = useState([]);
  const [toolsOn, setToolsOn] = useState(false);
  const [guard, setGuard] = useState('');
  const session = useRef(null);       // the session key while a conversation is open
  const voice = useRef(null);
  const threadEnd = useRef(null);

  const stop = useCallback(async () => {
    const key = session.current;
    session.current = null;
    const v = voice.current;
    voice.current = null;
    if (v) await v.leave().catch(() => {});
    if (key) await api(`/api/sessions/${key}/end`, 'POST').catch(() => {});
  }, []);

  // leaving or closing the page ends the conversation, so no agent is left running
  useEffect(() => {
    const bye = () => { if (session.current) navigator.sendBeacon(`/api/sessions/${session.current}/end`); };
    window.addEventListener('pagehide', bye);
    return () => { window.removeEventListener('pagehide', bye); stop(); };
  }, [stop]);

  // what is missing is said before anyone presses Talk
  useEffect(() => {
    let current = true;
    api('/api/status')
      .then((s) => {
        if (!current) return;
        setToolsOn(Boolean(s.tools));
        setGuard(s.guard || '');
        if (!s.ready) setError(fill(t.errors.notReady, { missing: s.missing.join('; ') }));
      })
      .catch(() => {});
    return () => { current = false; };
  }, []);

  useEffect(() => {
    if (phase !== 'live') return undefined;
    let current = true;
    let said = [];          // the conversation as last read, for placing a card in the thread
    let lastSeq = 0;
    const readLines = async () => {
      const key = session.current;
      if (!key) return;
      try {
        const got = await api(`/api/sessions/${key}/transcript`);
        if (current && session.current === key && got.lines.length >= said.length) {
          said = got.lines;
          setLines(got.lines);
        }
      } catch { /* the next tick tries again */ }
    };
    const readCards = async () => {
      const key = session.current;
      if (!key) return;
      try {
        const got = await api(`/api/sessions/${key}/cards?after=${lastSeq}`);
        if (!current || session.current !== key || !got.cards.length) return;
        lastSeq = got.last;
        // where the card belongs: after what the customer just asked. The conversation is read first so the
        // question is already in it; the agent's answer to it is drawn after the card.
        await readLines();
        const after = said.length && said[said.length - 1].speaker === 'AGENT' ? said.length - 1 : said.length;
        setCards((had) => [...had, ...got.cards.filter((c) => !had.some((h) => h.seq === c.seq)).map((c) => ({ ...c, after }))]);
      } catch (e) {
        // the agent said goodbye and closed the conversation (end_conversation): the page leaves too
        if (e?.status === 404 && current && session.current === key) { stop(); setPhase('ended'); }
      }
    };
    readLines();
    const a = setInterval(readLines, TRANSCRIPT_MS);
    const b = setInterval(readCards, CARDS_MS);
    return () => { current = false; clearInterval(a); clearInterval(b); };
  }, [phase, stop]);

  useEffect(() => { threadEnd.current?.scrollIntoView({ block: 'end' }); }, [lines, cards]);

  const talk = async () => {
    setLines([]);
    setCards([]);
    setAgentHere(false);
    setMuted(false);
    setError('');
    setPhase('starting');
    try {
      // the microphone first: an agent is only started for someone who can speak to it
      await askMicrophone();
      const info = await api('/api/sessions', 'POST');
      session.current = info.sessionKey;
      const joined = await joinVoice(info, {
        onAgent: (here) => {
          setAgentHere(here);
          // the agent left by itself (idle, or its goodbye): the conversation is over
          if (!here && session.current === info.sessionKey) { stop(); setPhase('ended'); }
        },
        onLevels: setLevels,
        onDropped: () => { setError(t.errors.dropped); stop(); setPhase('ended'); },
      });
      if (session.current !== info.sessionKey) {
        // the page was left while the audio was connecting: nothing is kept open
        await joined.leave().catch(() => {});
        return;
      }
      voice.current = joined;
      setPhase('live');
    } catch (e) {
      await stop();
      setError(e.microphone ? t.errors.mic : e.message || t.errors.start);
      setPhase('idle');
    }
  };

  const end = async () => {
    setPhase('ending');
    await stop();
    setPhase('ended');
  };

  const toggleMute = () => {
    const next = !muted;
    voice.current?.setMuted(next);
    setMuted(next);
  };

  const live = phase === 'live';
  const resting = phase === 'idle' || phase === 'ended';
  const speaking = live && levels.agent > 0.08;
  const status = phase === 'starting' ? t.state.starting
    : phase === 'ended' || phase === 'ending' ? t.state.ended
    : !live ? t.state.idle
    : !agentHere ? t.state.waiting
    : speaking ? t.state.speaking
    : muted ? t.state.muted : t.state.listening;
  const pulse = live ? Math.max(levels.agent, muted ? 0 : levels.you) : 0;
  const started = lines.length > 0 || cards.length > 0;
  const newest = cards.length ? cards[cards.length - 1].seq : null;
  const drawCard = (c) => <li key={`card-${c.seq}`} className="sa-turn sa-turn-card"><ToolCard card={c} latest={c.seq === newest} /></li>;

  return (
    <div className={`sa-page sa-phase-${phase}`}>
      <header className="sa-top">
        <h1 className="sa-title">{t.title}</h1>
        <span className="sa-tag">{t.tag}</span>
      </header>

      <main className="sa-thread" aria-label={t.transcript.title}>
        {!started && (
          <div className="sa-hero">
            <VoiceWave level={pulse} live={live && agentHere} size="large" />
            <h2 className="sa-hero-title">{resting ? t.hero.ready : t.hero.live}</h2>
            <p className="sa-hero-sub">{t.hero.hint}</p>
            <ul className="sa-tries" aria-label={t.hero.triesLabel}>
              {t.hero.tries.map((line) => <li key={line} className="sa-try">{line}</li>)}
            </ul>
          </div>
        )}

        {started && (
          <ol className="sa-turns">
            {lines.map((l, i) => [
              ...cards.filter((c) => c.after === i).map(drawCard),
              <li key={`line-${i}`} className={`sa-turn sa-turn-${l.speaker === 'AGENT' ? 'agent' : 'you'}`}>
                {l.speaker === 'AGENT' && <span className="sa-avatar" aria-hidden="true" />}
                <div className="sa-say">
                  <span className="sa-say-who">{l.speaker === 'AGENT' ? t.transcript.agent : t.transcript.you}</span>
                  <p>{l.text}</p>
                </div>
              </li>,
            ])}
            {cards.filter((c) => c.after >= lines.length).map(drawCard)}
            <li ref={threadEnd} className="sa-thread-end" aria-hidden="true" />
          </ol>
        )}
      </main>

      <footer className="sa-dock">
        {error && <p className="sa-error" role="alert">{error}</p>}
        <div className="sa-bar">
          <VoiceWave level={pulse} live={live && agentHere} size="small" />
          <p className="sa-status" role="status" aria-live="polite">{status}</p>
          {resting && <button type="button" className="sa-btn sa-btn-primary" onClick={talk}>{phase === 'ended' ? t.again : t.talk}</button>}
          {phase === 'starting' && <button type="button" className="sa-btn sa-btn-primary" disabled>{t.starting}</button>}
          {(live || phase === 'ending') && (
            <>
              <button type="button" className="sa-btn sa-btn-icon" aria-pressed={muted} aria-label={muted ? t.unmute : t.mute}
                      title={muted ? t.unmute : t.mute} disabled={phase === 'ending'} onClick={toggleMute}>
                {muted ? MIC_OFF : MIC}
              </button>
              <button type="button" className="sa-btn sa-btn-primary" disabled={phase === 'ending'} onClick={end}>{phase === 'ending' ? t.ending : t.end}</button>
            </>
          )}
        </div>
        <p className="sa-credit">{!toolsOn ? t.credit.off : guard ? t.credit.guarded : t.credit.on}</p>
      </footer>
    </div>
  );
}
