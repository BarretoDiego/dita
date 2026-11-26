//! Dictionary lines (relay/src/core/dictionary.ts): `termo` or `errado => certo`.

use std::sync::LazyLock;

use regex::{Regex, RegexBuilder};

use crate::js;

#[derive(Default, Clone, Debug, PartialEq)]
pub struct Dictionary {
    pub terms: Vec<String>,
    pub replacements: Vec<(String, String)>,
}

fn push_unique(terms: &mut Vec<String>, t: &str) {
    if !terms.iter().any(|x| x == t) {
        terms.push(t.to_owned());
    }
}

/// `line.split(/\s*(?:=>|->)\s*/)` with exactly two non-empty parts.
fn split_arrow(line: &str) -> Option<(&str, &str)> {
    let mut parts = Vec::new();
    let mut rest = line;
    loop {
        let found = [rest.find("=>"), rest.find("->")]
            .into_iter()
            .flatten()
            .min();
        let Some(at) = found else {
            parts.push(rest);
            break;
        };
        parts.push(rest[..at].trim_end_matches(js::is_space));
        rest = rest[at + 2..].trim_start_matches(js::is_space);
    }
    match parts.as_slice() {
        [from, to] if !from.is_empty() && !to.is_empty() => Some((from, to)),
        _ => None,
    }
}

pub fn parse(lines: &[String]) -> Dictionary {
    let mut d = Dictionary::default();
    for raw in lines.iter().flat_map(|l| l.split('\n')) {
        let line = js::trim(raw.strip_suffix('\r').unwrap_or(raw));
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        if let Some((from, to)) = split_arrow(line) {
            d.replacements.push((from.to_owned(), to.to_owned()));
            push_unique(&mut d.terms, to);
            continue;
        }
        for t in line.split(',') {
            let term = js::trim(t);
            if !term.is_empty() {
                push_unique(&mut d.terms, term);
            }
        }
    }
    d
}

pub fn merge(dicts: &[&Dictionary]) -> Dictionary {
    let mut out = Dictionary::default();
    let mut seen: Vec<String> = Vec::new();
    for d in dicts {
        for t in &d.terms {
            push_unique(&mut out.terms, t);
        }
        for (from, to) in &d.replacements {
            let key = from.to_lowercase();
            if seen.contains(&key) {
                continue;
            }
            seen.push(key);
            out.replacements.push((from.clone(), to.clone()));
        }
    }
    out
}

static WORD: LazyLock<Option<Regex>> = LazyLock::new(|| Regex::new(r"^[\p{L}\p{N}]$").ok());

fn is_word(c: Option<char>) -> bool {
    let (Some(c), Some(re)) = (c, WORD.as_ref()) else {
        return false;
    };
    let mut buf = [0_u8; 4];
    re.is_match(c.encode_utf8(&mut buf))
}

/// `String.prototype.replace` replacement patterns (`$$`, `$&`, `` $` ``, `$'`).
fn expand(to: &str, text: &str, start: usize, end: usize, out: &mut String) {
    let mut chars = to.char_indices().peekable();
    while let Some((_, c)) = chars.next() {
        if c != '$' {
            out.push(c);
            continue;
        }
        match chars.peek().map(|(_, n)| *n) {
            Some('$') => {
                out.push('$');
                chars.next();
            }
            Some('&') => {
                out.push_str(&text[start..end]);
                chars.next();
            }
            Some('`') => {
                out.push_str(&text[..start]);
                chars.next();
            }
            Some('\'') => {
                out.push_str(&text[end..]);
                chars.next();
            }
            _ => out.push('$'),
        }
    }
}

/// Whole-word, case-insensitive (Unicode) replacement: `(?<![\p{L}\p{N}])from(?![\p{L}\p{N}])`, flags `giu`.
pub fn apply(text: &str, replacements: &[(String, String)]) -> String {
    let mut out = text.to_owned();
    for (from, to) in replacements {
        let Ok(re) = RegexBuilder::new(&regex::escape(from))
            .case_insensitive(true)
            .build()
        else {
            continue;
        };
        let src = out;
        let mut result = String::with_capacity(src.len());
        let mut copied = 0;
        let mut pos = 0;
        while pos <= src.len() {
            let Some(m) = re.find_at(&src, pos) else {
                break;
            };
            let before = src[..m.start()].chars().next_back();
            let after = src[m.end()..].chars().next();
            if m.is_empty() || is_word(before) || is_word(after) {
                // retry one character later, like the regex engine does after a failed lookaround
                pos = m.start() + src[m.start()..].chars().next().map_or(1, char::len_utf8);
                continue;
            }
            result.push_str(&src[copied..m.start()]);
            expand(to, &src, m.start(), m.end(), &mut result);
            copied = m.end();
            pos = m.end();
        }
        result.push_str(&src[copied..]);
        out = result;
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn lines(v: &[&str]) -> Vec<String> {
        v.iter().map(|s| (*s).to_owned()).collect()
    }

    #[test]
    fn parses_terms_and_corrections() {
        let d = parse(&lines(&[
            "plugin, fork",
            "# comentário",
            "login => plugin",
            "a -> b -> c",
            "  ",
            "deploy\r\nmerge",
        ]));
        assert_eq!(
            d.terms,
            vec!["plugin", "fork", "a -> b -> c", "deploy", "merge"]
        );
        assert_eq!(d.replacements, vec![("login".into(), "plugin".into())]);
    }

    #[test]
    fn replaces_whole_words_ignoring_case() {
        let r = vec![
            ("login".to_owned(), "plugin".to_owned()),
            ("pr".to_owned(), "PR".to_owned()),
        ];
        assert_eq!(
            apply("Instalei o LOGIN e o loginx; abre um pr.", &r),
            "Instalei o plugin e o loginx; abre um PR."
        );
        assert_eq!(
            apply("ação login", &[("ação".into(), "deploy".into())]),
            "deploy login"
        );
        assert_eq!(apply("x", &[("x".into(), "[$&]$$".into())]), "[x]$");
    }

    #[test]
    fn retries_inside_a_rejected_match() {
        assert_eq!(apply("ba-a-a", &[("a-a".into(), "Z".into())]), "ba-Z");
    }

    #[test]
    fn merge_keeps_server_first() {
        let server = parse(&lines(&["Login => Plugin"]));
        let client = parse(&lines(&["login => outro", "fork"]));
        let m = merge(&[&server, &client]);
        assert_eq!(m.replacements, vec![("Login".into(), "Plugin".into())]);
        assert_eq!(m.terms, vec!["Plugin", "outro", "fork"]);
    }
}
