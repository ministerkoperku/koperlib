// fake java on the other end of __kq, enough to run a real looking addon script end to end
use super::*;
use std::sync::Mutex;

static SEEN: Mutex<Vec<String>> = Mutex::new(Vec::new());
static STASH: Mutex<Vec<u8>> = Mutex::new(Vec::new());

extern "C" fn fake_java(req: *const u8, len: i32, out: *mut u8, cap: i32) -> i32 {
    let answer: String = if len < 0 {
        String::from_utf8(STASH.lock().unwrap().clone()).unwrap()
    } else {
        let text = unsafe { std::str::from_utf8(std::slice::from_raw_parts(req, len as usize)).unwrap().to_string() };
        SEEN.lock().unwrap().push(text.clone());
        if text.contains("\"op\":\"players\"") {
            r#"[{"e":"u-1","ty":"minecraft:player","p":1,"n":"koper"}]"#.into()
        } else if text.contains("\"op\":\"ent\"") {
            r#"{"ok":true,"x":1.5,"y":64,"z":-2,"dim":"minecraft:overworld","hp":20,"mhp":20,"tags":["vip"],"gm":"survival","head":{"x":1.5,"y":65.6,"z":-2},"look":{"x":0,"y":0,"z":1}}"#.into()
        } else if text.contains("\"op\":\"spawn\"") {
            r#"{"e":"u-2","ty":"kbt:koper_bug"}"#.into()
        } else if text.contains("\"op\":\"ents.ray\"") {
            "[]".into()
        } else if text.contains("\"op\":\"form\"") {
            "7".into()
        } else if text.contains("\"op\":\"big\"") {
            format!("\"{}\"", "x".repeat(40000))
        } else {
            "null".into()
        }
    };
    let bytes = answer.as_bytes();
    if bytes.len() > cap as usize {
        *STASH.lock().unwrap() = bytes.to_vec();
        return bytes.len() as i32;
    }
    unsafe { std::ptr::copy_nonoverlapping(bytes.as_ptr(), out, bytes.len()) };
    bytes.len() as i32
}

fn seen_has(needle: &str) -> bool {
    SEEN.lock().unwrap().iter().any(|s| s.contains(needle))
}

#[test]
fn addon_runs_end_to_end() {
    let dir = std::env::temp_dir().join(format!("koper_js_test_{}", std::process::id()));
    std::fs::create_dir_all(dir.join("lib")).unwrap();
    std::fs::write(dir.join("lib/util.js"), "export const hi = (p) => `hi ${p.name}`;").unwrap();
    std::fs::write(dir.join("main.js"), r#"
        import { world, system, ItemStack } from "@minecraft/server";
        import { ActionFormData } from "@minecraft/server-ui";
        import { hi } from "./lib/util";
        let ticks = 0;
        system.runInterval(() => { ticks++; if (ticks === 3) world.sendMessage("three ticks"); }, 1);
        world.afterEvents.playerSpawn.subscribe((ev) => {
            ev.player.sendMessage(hi(ev.player));
            if (ev.player.hasTag("vip")) ev.player.sendMessage("vip at " + ev.player.location.y);
            new ActionFormData().title("menu").button("a").show(ev.player).then((r) => world.sendMessage("picked " + r.selection));
        });
        world.beforeEvents.chatSend.subscribe((ev) => { if (ev.message === "bad") ev.cancel = true; });
        system.beforeEvents.startup.subscribe((ev) => {
            ev.itemComponentRegistry.registerCustomComponent("test:zap", { onUse(e, { params }) { e.source.sendMessage("zap " + params.power); } });
        });
        const s = new ItemStack("diamond", 3);
        if (s.typeId !== "minecraft:diamond" || s.amount !== 3) throw new Error("itemstack broke");
        globalThis.bigOne = () => __koper.ask("big");
    "#).unwrap();

    let root = std::ffi::CString::new(dir.to_str().unwrap()).unwrap();
    let h = js_create(root.as_ptr().cast());
    assert_ne!(h, 0);
    js_set_query(h, fake_java as *const () as usize);
    js_set_timeout(h, 2000);
    let entry = std::ffi::CString::new(dir.join("main.js").to_str().unwrap()).unwrap();
    assert_eq!(js_load(h, entry.as_ptr().cast()), 0, "module did not load: {:?}", SEEN.lock().unwrap());

    let call = |json: &str| -> String {
        let c = std::ffi::CString::new(json).unwrap();
        let mut out = vec![0u8; 4096];
        let n = js_call(h, c.as_ptr().cast(), out.as_mut_ptr(), out.len());
        String::from_utf8(out[..n as usize].to_vec()).unwrap()
    };

    call(r#"{"t":"init","major":2,"tick":0}"#);
    call(r#"{"t":"startup"}"#);
    for t in 1..=4 { call(&format!(r#"{{"t":"tick","tick":{t}}}"#)); }
    assert!(seen_has("three ticks"));

    call(r#"{"t":"ev","n":"playerSpawn","b":false,"d":{"player":{"$e":{"e":"u-1","ty":"minecraft:player","p":1,"n":"koper"}},"initialSpawn":true}}"#);
    assert!(seen_has("hi koper"));
    assert!(seen_has("vip at 64"));
    assert!(seen_has("\"op\":\"form\""));

    // form answer resolves the promise, the .then runs inside the same call
    call(r#"{"t":"form","fid":7,"sel":0}"#);
    assert!(seen_has("picked 0"));

    let cancel = call(r#"{"t":"ev","n":"chatSend","b":true,"d":{"sender":{"$e":{"e":"u-1","ty":"minecraft:player","p":1,"n":"koper"}},"message":"bad"}}"#);
    assert_eq!(cancel, r#"{"cancel":true}"#);
    let fine = call(r#"{"t":"ev","n":"chatSend","b":true,"d":{"sender":{"$e":{"e":"u-1","ty":"minecraft:player","p":1,"n":"koper"}},"message":"ok"}}"#);
    assert_eq!(fine, r#"{"cancel":false}"#);

    call(r#"{"t":"cc","kind":"item","ev":"onUse","comps":[{"n":"test:zap","p":{"power":9}}],"d":{"source":{"$e":{"e":"u-1","ty":"minecraft:player","p":1,"n":"koper"}}}}"#);
    assert!(seen_has("zap 9"));

    // answers bigger than the first buffer go through the stash path
    let c = std::ffi::CString::new(r#"{"t":"nothing"}"#).unwrap();
    let mut out = vec![0u8; 8];
    js_call(h, c.as_ptr().cast(), out.as_mut_ptr(), out.len());
    js_destroy(h);
}

#[test]
fn runaway_loop_gets_killed() {
    let dir = std::env::temp_dir().join(format!("koper_js_loop_{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("main.js"), "globalThis.__koper.on('tick', () => { while (true) {} });").unwrap();
    let root = std::ffi::CString::new(dir.to_str().unwrap()).unwrap();
    let h = js_create(root.as_ptr().cast());
    js_set_timeout(h, 50);
    let entry = std::ffi::CString::new(dir.join("main.js").to_str().unwrap()).unwrap();
    assert_eq!(js_load(h, entry.as_ptr().cast()), 0);
    let c = std::ffi::CString::new(r#"{"t":"tick","tick":1}"#).unwrap();
    let start = Instant::now();
    let mut out = vec![0u8; 64];
    js_call(h, c.as_ptr().cast(), out.as_mut_ptr(), out.len());
    assert!(start.elapsed().as_millis() < 2000);
    // vm is still usable after being interrupted
    let c = std::ffi::CString::new(r#"{"t":"nothing"}"#).unwrap();
    assert_eq!(js_call(h, c.as_ptr().cast(), out.as_mut_ptr(), out.len()), 0);
    js_destroy(h);
}

#[test]
fn imports_cannot_leave_the_pack() {
    let dir = std::env::temp_dir().join(format!("koper_js_jail_{}", std::process::id()));
    std::fs::create_dir_all(dir.join("pack")).unwrap();
    std::fs::write(dir.join("secret.js"), "export const s = 1;").unwrap();
    std::fs::write(dir.join("pack/main.js"), "import { s } from '../secret.js';").unwrap();
    let root = std::ffi::CString::new(dir.join("pack").to_str().unwrap()).unwrap();
    let h = js_create(root.as_ptr().cast());
    let entry = std::ffi::CString::new(dir.join("pack/main.js").to_str().unwrap()).unwrap();
    assert_eq!(js_load(h, entry.as_ptr().cast()), 1);
    js_destroy(h);
}

#[cfg(unix)]
#[test]
fn a_link_inside_the_pack_cannot_reach_outside_it() {
    let dir = std::env::temp_dir().join(format!("koper_js_link_jail_{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(dir.join("pack/inner")).unwrap();
    std::fs::create_dir_all(dir.join("outside")).unwrap();
    std::fs::write(dir.join("outside/secret.js"), "export const s = 1;").unwrap();
    std::fs::write(dir.join("pack/inner/ok.js"), "export const s = 2;").unwrap();
    std::os::unix::fs::symlink(dir.join("outside/secret.js"), dir.join("pack/file_link.js")).unwrap();
    std::os::unix::fs::symlink(dir.join("outside"), dir.join("pack/dir_link")).unwrap();
    // a link that stays inside the pack is nobody's problem
    std::os::unix::fs::symlink(dir.join("pack/inner/ok.js"), dir.join("pack/fine_link.js")).unwrap();
    std::fs::write(dir.join("pack/file.js"), "import { s } from './file_link.js';").unwrap();
    std::fs::write(dir.join("pack/dir.js"), "import { s } from './dir_link/secret.js';").unwrap();
    std::fs::write(dir.join("pack/fine.js"), "import { s } from './fine_link.js';").unwrap();
    let root = std::ffi::CString::new(dir.join("pack").to_str().unwrap()).unwrap();
    let load = |file: &str| {
        let h = js_create(root.as_ptr().cast());
        let entry = std::ffi::CString::new(dir.join("pack").join(file).to_str().unwrap()).unwrap();
        let code = js_load(h, entry.as_ptr().cast());
        js_destroy(h);
        code
    };
    assert_eq!(load("file.js"), 1, "a file link out of the pack was followed");
    assert_eq!(load("dir.js"), 1, "a folder link out of the pack was followed");
    assert_eq!(load("fine.js"), 0, "a link inside the pack was refused");
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn sample_addon_script_loads_and_runs() {
    // the same main.js the fullpack converter test uses, straight out of the java test resources
    let root = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../modules/koperlib-fullpack/src/test/resources/bedrock/koper_bedrock_test/BP/scripts");
    let root = root.canonicalize().unwrap();
    let croot = std::ffi::CString::new(root.to_str().unwrap()).unwrap();
    let h = js_create(croot.as_ptr().cast());
    js_set_query(h, fake_java as *const () as usize);
    js_set_timeout(h, 2000);
    let entry = std::ffi::CString::new(root.join("main.js").to_str().unwrap()).unwrap();
    assert_eq!(js_load(h, entry.as_ptr().cast()), 0, "{:?}", SEEN.lock().unwrap().iter().filter(|s| s.contains("error")).collect::<Vec<_>>());
    let call = |json: &str| -> String {
        let c = std::ffi::CString::new(json).unwrap();
        let mut out = vec![0u8; 4096];
        let n = js_call(h, c.as_ptr().cast(), out.as_mut_ptr(), out.len());
        String::from_utf8(out[..n.max(0) as usize].to_vec()).unwrap()
    };
    call(r#"{"t":"init","major":2,"tick":0}"#);
    call(r#"{"t":"startup"}"#);
    assert!(seen_has("\"op\":\"cmd.reg\"") && seen_has("kbt:menu"));
    let bug = call(r#"{"t":"ev","n":"chatSend","b":true,"d":{"sender":{"$e":{"e":"u-1","ty":"minecraft:player","p":1,"n":"koper"}},"message":"!bug please"}}"#);
    assert_eq!(bug, r#"{"cancel":true}"#);
    call(r#"{"t":"tick","tick":1}"#);
    assert!(seen_has("\"op\":\"spawn\"") && seen_has("kbt:koper_bug"));
    call(r#"{"t":"cc","kind":"item","ev":"onUse","comps":[{"n":"kbt:zap","p":{"power":7}}],"d":{"source":{"$e":{"e":"u-1","ty":"minecraft:player","p":1,"n":"koper"}}}}"#);
    assert!(seen_has("* zap for 7 *"));
    // nothing threw on the way
    assert!(!SEEN.lock().unwrap().iter().any(|s| s.contains("\"lvl\":\"error\"") && s.contains("kbt")), "{:?}", SEEN.lock().unwrap());
    js_destroy(h);
}

#[test]
fn unhandled_rejection_is_logged() {
    let dir = std::env::temp_dir().join(format!("koper_js_rej_{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("main.js"), r#"
        import { MessageBox, ObservableString } from "@minecraft/server-ui";
        async function start() { throw new Error("no usable sites"); }
        start();
        Promise.reject(new Error("caught later")).catch(() => {});
        const o = new ObservableString("a");
        let got = "";
        o.subscribe((v) => { got = v; });
        o.setData("b");
        if (got !== "b" || o.getData() !== "b" || typeof MessageBox !== "function") throw new Error("observable broke");
    "#).unwrap();
    let root = std::ffi::CString::new(dir.to_str().unwrap()).unwrap();
    let h = js_create(root.as_ptr().cast());
    js_set_query(h, fake_java as *const () as usize);
    js_set_timeout(h, 2000);
    let entry = std::ffi::CString::new(dir.join("main.js").to_str().unwrap()).unwrap();
    assert_eq!(js_load(h, entry.as_ptr().cast()), 0, "module did not load: {:?}", SEEN.lock().unwrap());
    assert!(seen_has("Unhandled promise rejection: Error: no usable sites"), "{:?}", SEEN.lock().unwrap());
    assert!(!seen_has("caught later"));
    js_destroy(h);
}

#[test]
fn permutation_with_state_updates_either_alias_spelling() {
    extern "C" fn permutations(req: *const u8, len: i32, out: *mut u8, _cap: i32) -> i32 {
        let text = unsafe { std::str::from_utf8(std::slice::from_raw_parts(req, len as usize)).unwrap() };
        let q: serde_json::Value = serde_json::from_str(text).unwrap();
        let answer = if q["op"] == "perm" {
            // Gson visits the state object in wire order, applying the last spelling of a property.
            let java_at = text.find("\"test_active\"").unwrap();
            let bedrock_at = text.find("\"test:active\"").unwrap();
            let last = if java_at > bedrock_at { "test_active" } else { "test:active" };
            serde_json::json!({"ty":"test:block", "st": {"test_active": q["st"][last], "test:active": q["st"][last]}}).to_string()
        } else {
            if q["op"] == "log" { eprintln!("{}", q["msg"]); }
            "null".into()
        };
        unsafe { std::ptr::copy_nonoverlapping(answer.as_ptr(), out, answer.len()) };
        answer.len() as i32
    }
    let dir = std::env::temp_dir().join(format!("koper_js_alias_{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("main.js"), r#"
        import { BlockPermutation } from "@minecraft/server";
        const original = new BlockPermutation("test:block", {test_active: false, "test:active": false});
        const javaUpdate = original.withState("test_active", true);
        if (javaUpdate.getState("test_active") !== true || javaUpdate.getState("test:active") !== true)
            throw new Error("Java spelling was overridden by the stale original alias");
        const bedrockUpdate = javaUpdate.withState("test:active", false);
        if (bedrockUpdate.getState("test_active") !== false || bedrockUpdate.getState("test:active") !== false)
            throw new Error("original spelling was overridden by the stale Java alias");
        if (original.getState("test_active") !== false) throw new Error("withState mutated the original");
    "#).unwrap();
    let root = std::ffi::CString::new(dir.to_str().unwrap()).unwrap();
    let h = js_create(root.as_ptr().cast());
    js_set_query(h, permutations as *const () as usize);
    js_set_timeout(h, 2000);
    let entry = std::ffi::CString::new(dir.join("main.js").to_str().unwrap()).unwrap();
    let result = js_load(h, entry.as_ptr().cast());
    js_destroy(h);
    assert_eq!(result, 0, "updating either spelling must update the shared property");
}

#[test]
fn missing_dynamic_properties_are_undefined_and_storage_can_initialize() {
    static VALUES: Mutex<Vec<(String, String)>> = Mutex::new(Vec::new());
    extern "C" fn properties(req: *const u8, len: i32, out: *mut u8, _cap: i32) -> i32 {
        let text = unsafe { std::str::from_utf8(std::slice::from_raw_parts(req, len as usize)).unwrap() };
        let q: serde_json::Value = serde_json::from_str(text).unwrap();
        let answer = if q["op"] == "dyn" {
            let key = format!("{}|{}", q["o"], q["k"]);
            let mut values = VALUES.lock().unwrap();
            if q["a"] == "set" {
                values.retain(|(k, _)| k != &key);
                if !q["v"].is_null() { values.push((key, q["v"].to_string())); }
                "null".into()
            } else {
                values.iter().find(|(k, _)| k == &key).map(|(_, v)| v.clone()).unwrap_or("null".into())
            }
        } else {
            if q["op"] == "log" { eprintln!("{}", q["msg"]); }
            "null".into()
        };
        unsafe { std::ptr::copy_nonoverlapping(answer.as_ptr(), out, answer.len()) };
        answer.len() as i32
    }
    VALUES.lock().unwrap().clear();
    let dir = std::env::temp_dir().join(format!("koper_js_dyn_{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("main.js"), r#"
        import { Entity, world } from "@minecraft/server";
        const entity = new Entity("test:entity", "test:machine");
        for (const owner of [entity, world]) {
            if (owner.getDynamicProperty("absent") !== undefined)
                throw new Error("missing dynamic property must be undefined");
            for (const value of [0, false, "", {x: 1, y: 2, z: 3}]) {
                owner.setDynamicProperty("value", value);
                if (JSON.stringify(owner.getDynamicProperty("value")) !== JSON.stringify(value))
                    throw new Error("stored dynamic property changed");
            }
            owner.setDynamicProperty("value", undefined);
            if (owner.getDynamicProperty("value") !== undefined) throw new Error("deletion did not clear value");
            // Transactional storage distinguishes an absent manifest from a present but corrupt one.
            const validate = (raw) => {
                if (raw === undefined) return {generation: 0};
                if (typeof raw !== "string") throw new Error("unverified storage manifest");
                return JSON.parse(raw);
            };
            let rejected = false;
            try { validate(null); } catch { rejected = true; }
            if (!rejected) throw new Error("defined null must remain a corrupt manifest");
            const load = () => validate(owner.getDynamicProperty("storage:commit"));
            const current = load();
            if (current.generation !== 0) throw new Error("fresh storage was not empty");
            owner.setDynamicProperty("storage:commit", JSON.stringify({generation: 1}));
            if (load().generation !== 1) throw new Error("verified storage was overwritten");
        }
    "#).unwrap();
    let root = std::ffi::CString::new(dir.to_str().unwrap()).unwrap();
    let h = js_create(root.as_ptr().cast());
    js_set_query(h, properties as *const () as usize);
    js_set_timeout(h, 2000);
    let entry = std::ffi::CString::new(dir.join("main.js").to_str().unwrap()).unwrap();
    let result = js_load(h, entry.as_ptr().cast());
    js_destroy(h);
    assert_eq!(result, 0, "missing properties must allow fresh transactional storage");
}

#[test]
fn player_input_info_reads_live_movement_and_buttons() {
    static PHASE: AtomicUsize = AtomicUsize::new(0);
    extern "C" fn input(req: *const u8, len: i32, out: *mut u8, _cap: i32) -> i32 {
        let text = unsafe { std::str::from_utf8(std::slice::from_raw_parts(req, len as usize)).unwrap() };
        let q: serde_json::Value = serde_json::from_str(text).unwrap();
        let answer: String = match q["op"].as_str().unwrap_or("") {
            "ent" => {
                if q["e"] == "fallback" { r#"{"ok":true}"#.into() }
                else if PHASE.load(Ordering::Relaxed) == 0 {
                    r#"{"ok":true,"input":{"move":{"x":0,"y":0},"jump":false,"sneak":false}}"#.into()
                } else {
                    r#"{"ok":true,"input":{"move":{"x":-0.5,"y":1},"jump":true,"sneak":true}}"#.into()
                }
            }
            "test.phase" => { PHASE.store(q["value"].as_u64().unwrap() as usize, Ordering::Relaxed); "null".into() }
            _ => { if q["op"] == "log" { eprintln!("{}", q["msg"]); } "null".into() }
        };
        unsafe { std::ptr::copy_nonoverlapping(answer.as_ptr(), out, answer.len()) };
        answer.len() as i32
    }
    PHASE.store(0, Ordering::Relaxed);
    let dir = std::env::temp_dir().join(format!("koper_js_input_{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("main.js"), r#"
        import { Entity, Player, InputButton, ButtonState } from "@minecraft/server";
        const player = new Player("input", "minecraft:player");
        const info = player.inputInfo;
        const neutral = (info) => {
            if (info.getMovementVector().x !== 0 || info.getMovementVector().y !== 0
                || info.getButtonState(InputButton.Jump) !== ButtonState.Released
                || info.getButtonState(InputButton.Sneak) !== ButtonState.Released)
                throw new Error("neutral input was not released");
        };
        neutral(info);
        neutral(new Player("fallback", "minecraft:player").inputInfo);
        if (player.isJumping || new Player("fallback", "minecraft:player").isJumping)
            throw new Error("released or missing jump input must not jump");
        if (new Entity("fallback", "test:machine").isJumping)
            throw new Error("nonplayer without input must not jump");
        __koper.ask("test.phase", {value: 1});
        __koper.enter();
        const movement = info.getMovementVector();
        if (movement.x !== -0.5 || movement.y !== 1) throw new Error("movement input was ignored");
        if (info.getButtonState(InputButton.Jump) !== ButtonState.Pressed
            || info.getButtonState(InputButton.Sneak) !== ButtonState.Pressed)
            throw new Error("pressed buttons were ignored");
        if (!player.isJumping) throw new Error("isJumping ignored pressed input");
        movement.x = 99;
        if (info.getMovementVector().x !== -0.5) throw new Error("movement vector mutated the snapshot");
        __koper.ask("test.phase", {value: 0});
        __koper.enter();
        neutral(info);
        if (player.isJumping) throw new Error("isJumping ignored released input");
    "#).unwrap();
    let root = std::ffi::CString::new(dir.to_str().unwrap()).unwrap();
    let h = js_create(root.as_ptr().cast());
    js_set_query(h, input as *const () as usize);
    js_set_timeout(h, 2000);
    let entry = std::ffi::CString::new(dir.join("main.js").to_str().unwrap()).unwrap();
    let result = js_load(h, entry.as_ptr().cast());
    js_destroy(h);
    assert_eq!(result, 0, "inputInfo must expose current player input");
}
