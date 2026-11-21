export interface Dictionary {
  /** Termos a preservar/dar como dica aos modelos. */
  terms: string[];
  /** Correções determinísticas aplicadas depois da transcrição. */
  replacements: Array<{ from: string; to: string }>;
}

/**
 * Cada linha é um termo ("deploy") ou uma correção ("login => plugin").
 * Linhas vazias e começando com # são ignoradas. Vírgulas separam termos na mesma linha.
 */
export const parseDictionary = (lines: string[]): Dictionary => {
  const terms = new Set<string>();
  const replacements: Dictionary['replacements'] = [];
  for (const rawLine of lines.flatMap((l) => l.split(/\r?\n/))) {
    const line = rawLine.trim();
    if (!line || line.startsWith('#')) continue;
    const arrow = line.split(/\s*(?:=>|->)\s*/);
    if (arrow.length === 2 && arrow[0] && arrow[1]) {
      replacements.push({ from: arrow[0], to: arrow[1] });
      terms.add(arrow[1]);
      continue;
    }
    for (const t of line.split(',')) {
      const term = t.trim();
      if (term) terms.add(term);
    }
  }
  return { terms: [...terms], replacements };
};

export const mergeDictionaries = (...dicts: Dictionary[]): Dictionary => {
  const terms = new Set<string>();
  const seen = new Set<string>();
  const replacements: Dictionary['replacements'] = [];
  for (const d of dicts) {
    d.terms.forEach((t) => terms.add(t));
    for (const r of d.replacements) {
      const key = r.from.toLowerCase();
      if (seen.has(key)) continue;
      seen.add(key);
      replacements.push(r);
    }
  }
  return { terms: [...terms], replacements };
};

const escapeRegex = (s: string): string => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

/** Substitui palavras inteiras, sem diferenciar maiúsculas, respeitando acentos. */
export const applyReplacements = (text: string, replacements: Dictionary['replacements']): string => {
  let out = text;
  for (const { from, to } of replacements) {
    const re = new RegExp(`(?<![\\p{L}\\p{N}])${escapeRegex(from)}(?![\\p{L}\\p{N}])`, 'giu');
    out = out.replace(re, to);
  }
  return out;
};
