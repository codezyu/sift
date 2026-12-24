use rusqlite::{Connection, TransactionBehavior};
use serde_json::{json, Value};
use std::error::Error;

uniffi::setup_scaffolding!();
mod research;

type Result<T> = std::result::Result<T, Box<dyn Error>>;

fn initial() -> Value {
    let text = "为什么喝完咖啡，困意好像突然消失了？\n\n清醒的时间越长，睡眠压力通常越大。腺苷参与调节这种压力。咖啡因能阻断部分腺苷受体，让困意暂时变得不那么明显。\n\n被借走的清醒\n\n一杯咖啡能改变你感受到的困意，却不能代替睡眠。等咖啡因的作用逐渐减弱，那些被暂时遮住的疲倦可能再次出现。\n\n同样一杯咖啡，有人午后喝了仍能安睡，有人却会清醒到深夜。饮用时间和个体代谢差异，都会影响这种体验。";
    json!({"epoch":0,"current":0,"pages":[page("咖啡为什么能提神？",text)]})
}

fn page(title: &str, text: &str) -> Value {
    json!({"title":title,"original":text,"versions":[{"text":text,"previous":null}],"head":0})
}

fn head(p: &Value) -> usize {
    p["head"].as_u64().unwrap() as usize
}

fn body(p: &Value) -> &str {
    p["versions"][head(p)]["text"].as_str().unwrap()
}

// Android selections use UTF-16 code units. Never round half a surrogate.
fn offset(text: &str, pos: u64) -> Result<usize> {
    let mut n = 0;
    for (i, c) in text.char_indices() {
        if n == pos { return Ok(i); }
        n += c.len_utf16() as u64;
    }
    if n == pos { Ok(text.len()) } else { Err("选区已改变，请重新选择".into()) }
}

fn selection<'a>(text: &'a str, req: &Value) -> Result<(&'a str, usize)> {
    if req["whole"] == true { return Ok((text, text.len())); }
    let a = offset(text, req["start"].as_u64().ok_or("请选择文字")?)?;
    let b = offset(text, req["end"].as_u64().ok_or("请选择文字")?)?;
    let part = text.get(a..b).ok_or("选区无效")?;
    if part.trim().is_empty() { return Err("请选择文字".into()); }
    Ok((part,b))
}

fn revise(p: &mut Value, text: &str, source: Value) {
    let old = head(p);
    let versions = p["versions"].as_array_mut().unwrap();
    let next = versions.len();
    versions.push(json!({"text":text,"previous":old,"source":source}));
    p["head"] = json!(next);
}

fn sample(topic: &str) -> &'static str {
    if topic.contains("受体") {
        "可以把受体想象成细胞上的一把锁。腺苷像钥匙，能让这把锁传出信号。\n\n咖啡因也能占住某些锁孔，却不会像腺苷那样打开它们。这个比喻只说明竞争结合，不能概括全部神经活动。"
    } else if topic.contains("腺苷") || topic.contains("睡眠压力") {
        "腺苷是一种参与细胞信号传递的分子。清醒期间，脑内一些区域的腺苷水平会升高。\n\n腺苷与受体结合，可以影响神经细胞的活动。这是睡眠压力调节的一部分。\n\n继续选中「受体」，可以用一个日常比喻理解它的作用。"
    } else {
        "离线样例暂时只收录了咖啡、腺苷和受体相关的背景资料。当前选区和问题已记录，尚未进行联网检索。\n\n可继续选中「腺苷」或「受体」体验深入阅读。"
    }
}

fn apply(state: &mut Value, req: &Value) -> Result<()> {
    let op = req["op"].as_str().ok_or("缺少操作")?;
    if op == "read" { return Ok(()); }
    if req["epoch"] != state["epoch"] { return Err("页面已更新，请重新打开后操作".into()); }
    let id = state["current"].as_u64().unwrap() as usize;
    let pages = state["pages"].as_array_mut().unwrap();
    let p = &pages[id];
    let text = body(p);
    let target = match op {
        "open" => req["id"].as_u64().ok_or("页面不存在")? as usize,
        "new" | "edit" => {
            let content = req["text"].as_str().ok_or("缺少正文")?.trim();
            if content.is_empty() { return Err("请写下第一句话".into()); }
            if op == "new" {
                let title = content.lines().next().unwrap().chars().take(26).collect::<String>();
                pages.push(page(&title,content));
                pages.len()-1
            } else {
                if content == text { return Ok(()); }
                revise(&mut pages[id],content,Value::Null);
                id
            }
        }
        "search" => {
            let question = req["question"].as_str().ok_or("请填写问题")?;
            let mut root = research::article(question,req)?;
            root["question"] = json!(question);
            pages.push(root);
            pages.len()-1
        }
        "research" => {
            let (part,end) = selection(text,req)?;
            let question = req["question"].as_str().unwrap_or("").trim();
            let title = if question.is_empty() { part } else { question };
            let mut child = if req["online"] == true {
                research::article(title,req)?
            } else {
                page(&title.chars().take(70).collect::<String>(),sample(part))
            };
            child["parent"] = json!(id);
            child["base"] = json!(head(p));
            child["quote"] = json!(part);
            child["question"] = json!(question);
            child["anchor"] = json!(end);
            pages.push(child);
            pages.len()-1
        }
        "adopt" => {
            let parent = p["parent"].as_u64().ok_or("没有上页")? as usize;
            let base = &pages[parent];
            if p["base"] != base["head"] {
                return Err("上页已经修改。为保护现有内容，请回到上页重新选择研究位置".into());
            }
            let (part,_) = selection(text,req)?;
            let original = body(base);
            let anchor = p["anchor"].as_u64().unwrap() as usize;
            let end = original[anchor..].find("\n\n").map_or(original.len(),|n| anchor+n);
            let (merged,start,length) = if !p["evidence"].is_null() {
                research::merge(base,p,req)?
            } else {
                (format!("{}\n\n{}{}", &original[..end],part,&original[end..]),
                 original[..end].encode_utf16().count()+2,part.encode_utf16().count())
            };
            let source = json!({"page":id,"version":head(p),"excerpt":part,
                "start":start,"length":length});
            revise(&mut pages[parent],&merged,source);
            parent
        }
        "undo" => {
            let previous = p["versions"][head(p)]["previous"].as_u64().ok_or("没有可撤销的修改")?;
            pages[id]["head"] = json!(previous);
            id
        }
        _ => return Err("未知操作".into())
    };
    if target >= pages.len() { return Err("页面不存在".into()); }
    state["current"] = json!(target);
    state["epoch"] = json!(state["epoch"].as_u64().unwrap()+1);
    Ok(())
}

fn run(db: &mut Connection, req: &Value) -> Result<Value> {
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    tx.execute_batch("CREATE TABLE IF NOT EXISTS notebook(id INTEGER PRIMARY KEY, snapshot TEXT NOT NULL)")?;
    let snapshot: Option<String> = tx.query_row("SELECT (SELECT snapshot FROM notebook WHERE id=1)",[],|r|r.get(0))?;
    let mut state = match snapshot {
        Some(s) => serde_json::from_str(&s)?,
        None => initial()
    };
    if req["plan"] == true { return research::plan(&state,req); }
    apply(&mut state,req)?;
    if req["op"] != "read" {
        tx.execute("INSERT OR REPLACE INTO notebook VALUES (1,?1)",[state.to_string()])?;
    }
    tx.commit()?;
    Ok(state)
}

#[uniffi::export]
pub fn dispatch(path: String, request: String) -> String {
    let result = (|| -> Result<Value> {
        run(&mut Connection::open(path)?, &serde_json::from_str(&request)?)
    })();
    result.unwrap_or_else(|e|json!({"error":e.to_string()})).to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn utf16_boundaries() {
        assert_eq!(offset("书📖页",3).unwrap(),7);
        assert!(offset("书📖页",2).is_err());
    }

    #[test]
    fn partial_adoption_is_atomic_and_reversible() {
        let mut db=Connection::open_in_memory().unwrap();
        let first=run(&mut db,&json!({"op":"research","whole":true,"epoch":0})).unwrap();
        let original=body(&first["pages"][0]);
        let req=json!({"op":"adopt","start":0,"end":3,"epoch":1});
        let adopted=run(&mut db,&req).unwrap();
        assert_eq!(body(&adopted["pages"][0]),format!("{}\n\n可以把",original));
        assert!(run(&mut db,&req).is_err());
        let undone=run(&mut db,&json!({"op":"undo","epoch":2})).unwrap();
        assert_eq!(body(&undone["pages"][0]),original);
        assert_eq!(undone["pages"].as_array().unwrap().len(),2);
    }

    #[test]
    fn stale_branch_cannot_overwrite_edits() {
        let mut s=initial();
        apply(&mut s,&json!({"op":"research","whole":true,"epoch":0})).unwrap();
        apply(&mut s,&json!({"op":"open","id":0,"epoch":1})).unwrap();
        apply(&mut s,&json!({"op":"edit","text":"我的修改","epoch":2})).unwrap();
        apply(&mut s,&json!({"op":"open","id":1,"epoch":3})).unwrap();
        assert!(apply(&mut s,&json!({"op":"adopt","whole":true,"epoch":4})).is_err());
        assert_eq!(body(&s["pages"][0]),"我的修改");
    }
}
