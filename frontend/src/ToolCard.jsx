import { content as t } from './content.js';

/**
 * One tool call, drawn in the thread where the agent made it: which tool, what kind of action it is, what it was
 * asked with, and what came back. A refused call is drawn the same way, marked as not done.
 */
export default function ToolCard({ card, latest }) {
  const kind = t.kinds[card.kind] || t.kinds.READ;
  const args = Object.entries(card.arguments || {});
  return (
    <section className={`sa-card${latest ? ' sa-card-latest' : ''}${card.refused ? ' sa-card-refused' : ''}`}>
      <header className="sa-card-head">
        <div>
          <span className="sa-card-eyebrow">{card.tool}</span>
          <h3 className="sa-card-title">{card.title}</h3>
        </div>
        <span className="sa-card-pills">
          <span className={`sa-pill sa-tone-${kind.tone}`}>{kind.label}</span>
          {card.guard === 'ALLOWED' && <span className="sa-pill sa-tone-good">{t.card.allowed}</span>}
          {card.guard === 'BLOCKED' && <span className="sa-pill sa-tone-bad">{t.card.blocked}</span>}
          {card.refused && card.guard !== 'BLOCKED' && <span className="sa-pill sa-tone-bad">{t.card.refused}</span>}
        </span>
      </header>

      {card.facts?.length > 0 && (
        <dl className="sa-facts">
          {card.facts.map((f) => <div key={f.label}><dt>{f.label}</dt><dd>{f.value}</dd></div>)}
        </dl>
      )}

      {card.table && (
        <div className="sa-table-wrap">
          <table className="sa-table">
            <thead><tr>{card.table.head.map((h, i) => <th key={i}>{h}</th>)}</tr></thead>
            <tbody>
              {card.table.rows.map((row, r) => <tr key={r}>{row.map((cell, c) => <td key={c}>{cell}</td>)}</tr>)}
            </tbody>
          </table>
        </div>
      )}

      {card.note && <p className="sa-note">{card.note}</p>}

      {card.checks?.length > 0 && (
        <ol className="sa-checks" aria-label={t.card.checks}>
          {card.checks.map((c, i) => {
            const good = /^(passed|success)/.test(c.value);
            const skipped = /^skipped/.test(c.value);
            return (
              <li key={i} className={`sa-check sa-check-${good ? 'good' : skipped ? 'skip' : 'bad'}`}>
                <span className="sa-check-name">{c.label}</span>
                <span className="sa-check-value">{c.value}</span>
              </li>
            );
          })}
        </ol>
      )}

      {args.length > 0 && (
        <p className="sa-args">
          <span className="sa-args-label">{t.card.askedWith}</span>
          {args.map(([k, v]) => <code key={k}>{k}: {v}</code>)}
        </p>
      )}
    </section>
  );
}
