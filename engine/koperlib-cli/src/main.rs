//! `koperlib migrate`: rewrites Lua pack scripts from legacy names to the current api, using the
//! same `development/api/migrations.json` the scripting tests check against the tier table.
//! Dry run by default, `--write` saves. Whatever it cannot rewrite is listed with file and line.

use std::path::{Path, PathBuf};

mod migrate;

const RULES: &str = include_str!("../../../development/api/migrations.json");

const HELP: &str = "\
koperlib migrate <pack folder or .lua file> [--write] [--rules <file>]

  Rewrites legacy Lua api names to their replacements and lists what needs a manual edit.
  Without --write nothing is saved; the planned changes are printed.

  exit 0  nothing left to do by hand
  exit 2  some lines need a manual edit (listed)
  exit 1  the tool itself failed";

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    std::process::exit(match run(&args) {
        Ok(code) => code,
        Err(msg) => {
            eprintln!("koperlib: ERROR {msg}");
            1
        }
    });
}

fn run(args: &[String]) -> Result<i32, String> {
    if args.first().map(String::as_str) != Some("migrate") {
        println!("{HELP}");
        return Ok(if args.is_empty() || args[0] == "help" || args[0] == "--help" { 0 } else { 1 });
    }
    let mut write = false;
    let mut rules_text = RULES.to_string();
    let mut target: Option<PathBuf> = None;
    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "--write" => write = true,
            "--rules" => {
                i += 1;
                let file = args.get(i).ok_or("--rules needs a file")?;
                rules_text = std::fs::read_to_string(file).map_err(|e| format!("cannot read rules {file}: {e}"))?;
            }
            other if target.is_none() => target = Some(PathBuf::from(other)),
            other => return Err(format!("unexpected argument '{other}'")),
        }
        i += 1;
    }
    let target = target.ok_or("migrate needs a pack folder or a .lua file")?;
    let rules = migrate::parse_rules(&rules_text)?;
    let mut files = Vec::new();
    collect_lua(&target, &mut files)?;
    files.sort();
    if files.is_empty() {
        return Err(format!("no .lua files under {}", target.display()));
    }

    let (mut rewrites, mut manual, mut changed) = (0, 0, 0);
    for file in &files {
        let src = std::fs::read_to_string(file).map_err(|e| format!("cannot read {}: {e}", file.display()))?;
        let out = migrate::migrate(&src, &rules);
        for note in &out.notes {
            let kind = if note.manual { "MANUAL " } else { "rewrite" };
            println!("{kind} {}:{}: {}", file.display(), note.line, note.text);
        }
        rewrites += out.notes.iter().filter(|n| !n.manual).count();
        manual += out.notes.iter().filter(|n| n.manual).count();
        if out.text != src {
            changed += 1;
            if write {
                std::fs::write(file, &out.text).map_err(|e| format!("cannot write {}: {e}", file.display()))?;
            }
        }
    }
    let verb = if write { "rewritten" } else { "would be rewritten (dry run, pass --write to save)" };
    println!("{} files scanned, {rewrites} calls in {changed} files {verb}, {manual} need a manual edit", files.len());
    Ok(if manual > 0 { 2 } else { 0 })
}

fn collect_lua(path: &Path, out: &mut Vec<PathBuf>) -> Result<(), String> {
    let meta = std::fs::symlink_metadata(path).map_err(|e| format!("cannot open {}: {e}", path.display()))?;
    if meta.is_file() {
        if path.extension().is_some_and(|e| e == "lua") {
            out.push(path.to_path_buf());
        }
    } else if meta.is_dir() {
        // links are skipped on purpose, a pack folder should not make the tool edit files elsewhere
        for entry in std::fs::read_dir(path).map_err(|e| format!("cannot list {}: {e}", path.display()))? {
            let entry = entry.map_err(|e| e.to_string())?;
            collect_lua(&entry.path(), out)?;
        }
    }
    Ok(())
}
