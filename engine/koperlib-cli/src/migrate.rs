//! The rewriting itself. Works on text with comments and strings blanked out, so a legacy name in
//! a comment or a string is never touched and brackets inside strings never confuse the matcher.

#[derive(Debug, Clone, PartialEq)]
pub enum Kind {
    /// `obj:from(...)` becomes `obj:to(...)`
    RenameMethod,
    /// `koper.ns.from(obj, ...)` becomes `obj:to(...)`
    ToMethod,
    Manual,
}

#[derive(Debug, Clone)]
pub struct Rule {
    pub from: String,
    /// method name without the `Entity:` prefix; empty for manual rules
    pub to: String,
    pub kind: Kind,
    pub hint: String,
}

#[derive(Debug)]
pub struct Note {
    pub line: usize,
    pub manual: bool,
    pub text: String,
}

pub struct Outcome {
    pub text: String,
    pub notes: Vec<Note>,
}

pub fn parse_rules(json: &str) -> Result<Vec<Rule>, String> {
    let root: serde_json::Value = serde_json::from_str(json).map_err(|e| format!("rules are not json: {e}"))?;
    let list = root.get("rules").and_then(|r| r.as_array()).ok_or("rules file has no \"rules\" array")?;
    let mut out = Vec::new();
    for r in list {
        let field = |k: &str| r.get(k).and_then(|v| v.as_str()).unwrap_or("").to_string();
        let from = field("from");
        let kind = match field("kind").as_str() {
            "rename_method" => Kind::RenameMethod,
            "to_method" => Kind::ToMethod,
            "manual" => Kind::Manual,
            other => return Err(format!("rule for '{from}' has unknown kind '{other}'")),
        };
        let to = field("to");
        let to = to.rsplit(':').next().unwrap_or("").to_string();
        if from.is_empty() || (kind != Kind::Manual && to.is_empty()) {
            return Err(format!("rule '{from}' is missing \"from\" or \"to\""));
        }
        out.push(Rule { from, to, kind, hint: field("hint") });
    }
    Ok(out)
}

/// Same length as the input, with every comment and string body turned into spaces.
pub fn mask(src: &str) -> Vec<u8> {
    let b = src.as_bytes();
    let mut out = b.to_vec();
    let blank = |out: &mut Vec<u8>, from: usize, to: usize| {
        for c in &mut out[from..to] {
            if *c != b'\n' {
                *c = b' ';
            }
        }
    };
    // `[[`, `[=[` and so on: returns the level and where the body starts
    let long_open = |at: usize| -> Option<(usize, usize)> {
        if b.get(at) != Some(&b'[') {
            return None;
        }
        let mut j = at + 1;
        while b.get(j) == Some(&b'=') {
            j += 1;
        }
        (b.get(j) == Some(&b'[')).then(|| (j - at - 1, j + 1))
    };
    let long_close = |from: usize, level: usize| -> usize {
        let mut j = from;
        while j < b.len() {
            if b[j] == b']' {
                let mut k = j + 1;
                while b.get(k) == Some(&b'=') {
                    k += 1;
                }
                if k - j - 1 == level && b.get(k) == Some(&b']') {
                    return k + 1;
                }
            }
            j += 1;
        }
        b.len()
    };
    let mut i = 0;
    while i < b.len() {
        match b[i] {
            b'-' if b.get(i + 1) == Some(&b'-') => {
                let end = match long_open(i + 2) {
                    Some((level, body)) => long_close(body, level),
                    None => b[i..].iter().position(|c| *c == b'\n').map_or(b.len(), |p| i + p),
                };
                blank(&mut out, i, end);
                i = end;
            }
            q @ (b'"' | b'\'') => {
                let mut j = i + 1;
                while j < b.len() && b[j] != q && b[j] != b'\n' {
                    j += if b[j] == b'\\' { 2 } else { 1 };
                }
                let end = (j + 1).min(b.len());
                blank(&mut out, i + 1, j.min(b.len()));
                i = end;
            }
            b'[' => match long_open(i) {
                Some((level, body)) => {
                    let end = long_close(body, level);
                    blank(&mut out, i, end);
                    i = end;
                }
                None => i += 1,
            },
            _ => i += 1,
        }
    }
    out
}

fn ident(c: u8) -> bool {
    c.is_ascii_alphanumeric() || c == b'_'
}

fn skip_ws(m: &[u8], mut i: usize) -> usize {
    while i < m.len() && m[i].is_ascii_whitespace() {
        i += 1;
    }
    i
}

fn line_of(src: &str, at: usize) -> usize {
    src.as_bytes()[..at].iter().filter(|c| **c == b'\n').count() + 1
}

/// Every place `needle` stands as a whole name in the masked text. A needle that starts with `:`
/// is a method call, and whatever stands before the colon is the receiver, so only the end counts.
fn find_all(m: &[u8], needle: &[u8]) -> Vec<usize> {
    let method = needle.first() == Some(&b':');
    let mut hits = Vec::new();
    let mut i = 0;
    while i + needle.len() <= m.len() {
        if &m[i..i + needle.len()] == needle {
            let before = i.checked_sub(1).map(|p| m[p]);
            let after = m.get(i + needle.len()).copied();
            let clean_before = method || before.map_or(true, |c| !ident(c) && c != b'.');
            if clean_before && after.map_or(true, |c| !ident(c)) {
                hits.push(i);
            }
        }
        i += 1;
    }
    hits
}

/// From an opening bracket to one past its partner, or None when the file ends first.
fn matching(m: &[u8], open: usize) -> Option<usize> {
    let mut depth = 0usize;
    for (j, c) in m.iter().enumerate().skip(open) {
        match c {
            b'(' | b'[' | b'{' => depth += 1,
            b')' | b']' | b'}' => {
                depth -= 1;
                if depth == 0 {
                    return Some(j + 1);
                }
            }
            _ => {}
        }
    }
    None
}

/// `player`, `self.owner`, `list[1]`, `pick()`: things `:method()` can follow without brackets.
fn is_plain_receiver(m: &[u8]) -> bool {
    if m.is_empty() || !(m[0].is_ascii_alphabetic() || m[0] == b'_') {
        return false;
    }
    let mut depth = 0usize;
    for c in m {
        match c {
            b'(' | b'[' => depth += 1,
            b')' | b']' => depth = depth.saturating_sub(1),
            c if depth > 0 || ident(*c) || *c == b'.' || *c == b':' => {}
            _ => return false,
        }
    }
    true
}

pub fn migrate(src: &str, rules: &[Rule]) -> Outcome {
    let mut text = src.to_string();
    let mut notes = Vec::new();

    for rule in rules.iter().filter(|r| r.kind == Kind::RenameMethod) {
        let method = rule.from.rsplit(':').next().unwrap();
        let needle = format!(":{method}");
        let m = mask(&text);
        // back to front so earlier offsets stay valid while the text changes length
        for at in find_all(&m, needle.as_bytes()).into_iter().rev() {
            let line = line_of(&text, at);
            text.replace_range(at + 1..at + needle.len(), &rule.to);
            notes.push(Note { line, manual: false, text: format!(":{method}() -> :{}()", rule.to) });
        }
    }

    for rule in rules.iter().filter(|r| r.kind == Kind::ToMethod) {
        // one call per pass and a fresh mask each time: a legacy call nested in the arguments of
        // another one moves when the outer call is rewritten
        let mut refused: Vec<usize> = Vec::new();
        loop {
            let m = mask(&text);
            let hits = find_all(&m, rule.from.as_bytes());
            let Some(&at) = hits.iter().rev().find(|h| !refused.contains(&line_of(&text, **h))) else { break };
            let line = line_of(&text, at);
            let open = skip_ws(&m, at + rule.from.len());
            let close = if m.get(open) == Some(&b'(') { matching(&m, open) } else { None };
            let Some(close) = close else {
                refused.push(line);
                notes.push(Note {
                    line,
                    manual: true,
                    text: format!("{} is used without a plain call; call the :{} method on the entity instead", rule.from, rule.to),
                });
                continue;
            };
            // first top level comma splits the entity from the remaining arguments
            let (mut depth, mut comma) = (0usize, None);
            for j in open + 1..close - 1 {
                match m[j] {
                    b'(' | b'[' | b'{' => depth += 1,
                    b')' | b']' | b'}' => depth = depth.saturating_sub(1),
                    b',' if depth == 0 => {
                        comma = Some(j);
                        break;
                    }
                    _ => {}
                }
            }
            let recv_end = comma.unwrap_or(close - 1);
            let recv = text[open + 1..recv_end].trim().to_string();
            if recv.is_empty() {
                refused.push(line);
                notes.push(Note { line, manual: true, text: format!("{} is called without an entity", rule.from) });
                continue;
            }
            let recv_mask = mask(&recv);
            let recv = if is_plain_receiver(&recv_mask) { recv } else { format!("({recv})") };
            let rest = comma.map_or("", |c| text[c + 1..close - 1].trim_start()).to_string();
            let call = format!("{recv}:{}({rest})", rule.to);
            notes.push(Note { line, manual: false, text: format!("{}(...) -> {call}", rule.from) });
            text.replace_range(at..close, &call);
        }
    }

    let m = mask(&text);
    for rule in rules.iter().filter(|r| r.kind == Kind::Manual) {
        for at in find_all(&m, rule.from.as_bytes()) {
            notes.push(Note { line: line_of(&text, at), manual: true, text: format!("{} was removed: {}", rule.from, rule.hint) });
        }
    }
    notes.sort_by_key(|n| n.line);
    Outcome { text, notes }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rules() -> Vec<Rule> {
        parse_rules(include_str!("../../../development/api/migrations.json")).unwrap()
    }

    fn run(src: &str) -> Outcome {
        migrate(src, &rules())
    }

    #[test]
    fn the_shipped_rules_parse() {
        assert!(rules().len() >= 16);
    }

    #[test]
    fn method_renames() {
        let out = run("local d = e:get_look_direction()\nplayer:give_item('minecraft:stick', 2)\n");
        assert_eq!(out.text, "local d = e:get_look_dir()\nplayer:give('minecraft:stick', 2)\n");
        assert_eq!(out.notes.len(), 2);
        assert!(out.notes.iter().all(|n| !n.manual));
    }

    #[test]
    fn namespace_calls_become_methods() {
        let out = run("local p = koper.entity.get_pos(e)\nkoper.entity.teleport(self.owner, 1, 2, 3)\nkoper.entity.apply_effect( list[i] ,\"speed\", 20 )\n");
        assert_eq!(out.text, "local p = e:get_pos()\nself.owner:teleport(1, 2, 3)\nlist[i]:add_effect(\"speed\", 20 )\n");
    }

    #[test]
    fn an_expression_receiver_gets_brackets() {
        let out = run("koper.entity.get_id(a or b)\n");
        assert_eq!(out.text, "(a or b):get_id()\n");
    }

    #[test]
    fn nested_legacy_calls_both_convert() {
        let out = run("koper.entity.teleport(e, koper.entity.get_pos(other).x, f(1, 2), 0)\n");
        assert_eq!(out.text, "e:teleport(other:get_pos().x, f(1, 2), 0)\n");
    }

    #[test]
    fn comments_and_strings_are_left_alone() {
        let src = "-- koper.entity.get_pos(e) was the old way\nlocal s = \"e:give_item(1)\"\n--[[ koper.ui.screen ]]\nlocal t = [[koper.mixin.inject]]\n";
        let out = run(src);
        assert_eq!(out.text, src);
        assert!(out.notes.is_empty(), "{:?}", out.notes);
    }

    #[test]
    fn a_comma_inside_a_string_does_not_split_the_arguments() {
        let out = run("koper.entity.apply_effect(pick(\"a,b\"), \"x,y\")\n");
        assert_eq!(out.text, "pick(\"a,b\"):add_effect(\"x,y\")\n");
    }

    #[test]
    fn longer_names_are_not_mistaken_for_legacy_ones() {
        let src = "e:get_look_direction_smooth()\nmy.koper.entity.get_pos(e)\nkoper.entity.get_pos_exact(e)\n";
        let out = run(src);
        assert_eq!(out.text, src);
    }

    #[test]
    fn removed_names_and_bare_references_are_listed() {
        let out = run("local f = koper.entity.get_pos\nkoper.ui.screen('x')\n");
        assert_eq!(out.text, "local f = koper.entity.get_pos\nkoper.ui.screen('x')\n");
        let manual: Vec<_> = out.notes.iter().filter(|n| n.manual).collect();
        assert_eq!(manual.len(), 2);
        assert_eq!((manual[0].line, manual[1].line), (1, 2));
        assert!(manual[1].text.contains("guis/"));
    }

    #[test]
    fn a_second_run_changes_nothing() {
        let once = run("koper.entity.get_health(e)\ne:give_item('a', 1)\n");
        let twice = run(&once.text);
        assert_eq!(once.text, twice.text);
        assert!(twice.notes.is_empty());
    }
}
