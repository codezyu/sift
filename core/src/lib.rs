use rusqlite::{Connection, TransactionBehavior};
use serde_json::{json, Value};
use std::error::Error;

uniffi::setup_scaffolding!();
mod research;
mod curation;

type Result<T> = std::result::Result<T, Box<dyn Error>>;

fn initial() -> Value {
    json!({"epoch":0,"current":null,"pages":[],"schema":2})
}

// Version 1 reserved index zero for the bundled article. Remove untouched
// sample trees only. Existing branches and historical references stay intact.
fn migrate(state: &mut Value) -> bool {
    if state["schema"] == 2 { return false; }
    state["schema"] = json!(2);
    let current = state["current"].as_u64().unwrap_or(0) as usize;
    let pages = state["pages"].as_array_mut().unwrap();
    let mut keep: Vec<bool> = pages.iter().enumerate().map(|(i,p)|
        (i != 0 && p["parent"].is_null()) || !p["evidence"].is_null()
        || p["versions"].as_array().unwrap().len() > 1).collect();
    for p in pages.iter() {
        for v in p["versions"].as_array().unwrap() {
            if let Some(n) = v["source"]["page"].as_u64() { keep[n as usize] = true; }
        }
    }
    for i in (0..pages.len()).rev() {
        if keep[i] {
            if let Some(n) = pages[i]["parent"].as_u64() { keep[n as usize] = true; }
        }
    }
    let mut indices = vec![Value::Null;pages.len()];
    let mut next = Vec::new();
    for (i,mut p) in pages.drain(..).enumerate() {
        if keep[i] {
            indices[i] = json!(next.len());
            p["positionId"] = json!(i);
            next.push(p);
        }
    }
    for p in &mut next {
        if let Some(n) = p["parent"].as_u64() { p["parent"] = indices[n as usize].clone(); }
        for v in p["versions"].as_array_mut().unwrap() {
            if let Some(n) = v["source"]["page"].as_u64() {
                v["source"]["page"] = indices[n as usize].clone();
            }
        }
    }
    *pages = next;
    let fallback = pages.len().checked_sub(1);
    state["current"] = indices.get(current).filter(|n| !n.is_null()).cloned().unwrap_or_else(||json!(fallback));
    true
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

fn delete_page(state:&mut Value, id:usize, branch:bool) -> Result<()> {
    delete_pages(state,&[id],branch)
}

fn delete_pages(state:&mut Value, ids:&[usize], branch:bool) -> Result<()> {
    let previous=state["current"].as_u64().map(|n| n as usize);
    let pages = state["pages"].as_array_mut().ok_or("书库无法读取")?;
    if ids.is_empty() || ids.iter().any(|&i|i>=pages.len()) { return Err("请选择有效书页".into()); }
    let remove:std::collections::HashSet<_>=ids.iter().copied().collect();
    let mut remap = vec![None;pages.len()];
    let mut retained = Vec::new();
    for (i,mut p) in pages.drain(..).enumerate() {
        if remove.contains(&i) { continue; }
        if let Some(parent) = p["parent"].as_u64() {
            match remap[parent as usize] {
                Some(n) => p["parent"] = json!(n),
                None if branch => continue,
                None => {
                    for field in ["parent","anchor","base","quote"] {
                        p.as_object_mut().unwrap().remove(field);
                    }
                }
            }
        }
        if p["positionId"].is_null() && p["scrollKey"].is_null() {
            p["scrollKey"] = json!(format!("book:{}",i));
        }
        remap[i] = Some(retained.len());
        retained.push(p);
    }
    for p in &mut retained {
        for v in p["versions"].as_array_mut().unwrap() {
            if let Some(old) = v["source"]["page"].as_u64() {
                match remap[old as usize] {
                    Some(n) => v["source"]["page"] = json!(n),
                    None => v["source"] = Value::Null,
                }
            }
        }
    }
    let last = retained.len().checked_sub(1);
    *pages = retained;
    state["current"] = json!(previous.and_then(|i|remap[i]).or(last));
    state["epoch"] = json!(state["epoch"].as_u64().unwrap()+1);
    Ok(())
}

fn contains_result(p:&Value,task:&str) -> bool {
    p["taskId"]==task || p["versions"].as_array().unwrap().iter().any(|v| v["taskId"]==task)
}

fn labels(value:&Value) -> Value {
    let mut result = Vec::new();
    for tag in value.as_array().into_iter().flatten().filter_map(Value::as_str) {
        let trimmed=tag.trim().trim_start_matches('#').trim();
        if trimmed.is_empty() || trimmed.chars().count()>24 || trimmed.chars().any(char::is_control) { continue; }
        if !result.contains(&trimmed) { result.push(trimmed); }
        if result.len()==12 { break; }
    }
    json!(result)
}

fn resolve(pages:&[Value],key:&str) -> Result<usize> {
    pages.iter().enumerate().position(|(i,p)| {
        let identity = if let Some(n) = p["positionId"].as_u64() { n.to_string() }
            else { p["scrollKey"].as_str().map(str::to_owned).unwrap_or_else(||format!("book:{i}")) };
        identity==key
    }).ok_or_else(||"原书页已删除，任务已停止".into())
}

fn inputs<'a>(pages:&'a [Value],req:&Value)->Result<Vec<&'a Value>> {
    let refs=req["books"].as_array().ok_or("缺少书页")?;
    if refs.len()!=2 || refs[0]["key"]==refs[1]["key"] { return Err("请选择两篇不同的书页".into()); }
    refs.iter().map(|v| {
        let p=&pages[resolve(pages,v["key"].as_str().ok_or("书页标识缺失")?)?];
        if p["head"]!=v["version"] || p["parent"].is_number() { return Err("来源已改变，请重新选择书页".into()); }
        Ok(p)
    }).collect()
}

fn apply(state: &mut Value, req: &Value) -> Result<()> {
    let op = req["op"].as_str().ok_or("缺少操作")?;
    if op == "read" { return Ok(()); }
    if req["epoch"] != state["epoch"] { return Err("页面已更新，请重新打开后操作".into()); }
    let id = state["current"].as_u64().unwrap_or(0) as usize;
    if op == "delete" {
        if let Some(books)=req["books"].as_array() {
            let pages=state["pages"].as_array().ok_or("书库无法读取")?;
            let mut ids=Vec::new();
            for book in books {
                let n=resolve(pages,book["key"].as_str().ok_or("无效书页")?)?;
                if pages[n]["head"]!=book["version"] {return Err("书页已更新，请重新确认".into());}
                ids.push(n);
            }
            if req["branch"]==true {
                let mut all:std::collections::HashSet<_>=ids.iter().copied().collect();
                for (i,p) in pages.iter().enumerate() {
                    if p["parent"].as_u64().is_some_and(|n|all.contains(&(n as usize))) {
                        all.insert(i);
                    }
                }
                if req["treeSize"]!=json!(all.len()) { return Err("研究分支已变化，请重新确认".into()); }
            }
            return delete_pages(state,&ids,req["branch"]==true);
        }
        let n=match req["book"].as_str() {
            Some(key)=>resolve(state["pages"].as_array().unwrap(),key)?,
            None=>id
        };
        if req["expectedHead"].is_number() && state["pages"][n]["head"]!=req["expectedHead"] {
            return Err("书页已更新，请重新确认".into());
        }
        return delete_page(state,n,req["branch"] == true);
    }
    if op=="rename" {
        let pages=state["pages"].as_array_mut().unwrap();
        let n=resolve(pages,req["book"].as_str().ok_or("书页不存在")?)?;
        let title=req["title"].as_str().map(str::trim).filter(|v|!v.is_empty()).ok_or("请填写标题")?;
        pages[n]["title"]=json!(title);
        state["epoch"]=json!(state["epoch"].as_u64().unwrap()+1);
        return Ok(());
    }
    if op=="labelBooks" {
        let pages=state["pages"].as_array_mut().unwrap();
        let tags=labels(&req["tags"]);
        for key in req["keys"].as_array().ok_or("没有选择书页")? {
            let n=resolve(pages,key.as_str().ok_or("书页不存在")?)?;
            pages[n]["tags"]=tags.clone();
        }
        state["epoch"]=json!(state["epoch"].as_u64().unwrap()+1);
        return Ok(());
    }
    let next_key = format!("revision:{}",state["epoch"]);
    let pages = state["pages"].as_array_mut().unwrap();
    let count = pages.len();
    if pages.is_empty() && !matches!(op, "new" | "search" | "import") { return Err("请先打开书页".into()); }
    if matches!(op,"edit" | "curate" | "replace" | "delete" | "undo" | "setSummary") && req["expectedHead"].is_number()
        && pages[id]["head"] != req["expectedHead"] {
        return Err("后台已更新正文，请先查看最新版本".into());
    }
    let target = match op {
        "curate" | "tidy" => {
            let p=&pages[id];
            let edited=if op=="tidy" { curation::tidy(p,req)? }
                else { curation::draft(body(p),&req["marks"],req["only"]==true)? };
            curation::save(&mut pages[id],edited,Value::Null)?;
            id
        }
        "replace" | "rewrite" => {
            let p=&pages[id];
            let (part,end)=selection(body(p),req)?;
            let begin=end-part.len();
            let value=if op=="rewrite" {research::answer(&req["analysis"])?}
                else {req["text"].as_str().ok_or("缺少正文")?};
            if part==value { return Err("内容没有变化".into()); }
            let verification=if req["verify"]==true { Some(research::evidence(&req["searchMessage"])?) } else { None };
            curation::replace(&mut pages[id],begin,end,value,Value::Null)?;
            let version=head(&pages[id]);
            let revision=&mut pages[id]["versions"][version];
            revision["change"]=json!({"start":req["start"],"length":value.encode_utf16().count()});
            if let Some(notes)=verification { revision["verification"]=notes; }
            id
        }
        "combine" => {
            let pair=inputs(pages,req)?;
            let answer=research::answer(&req["analysis"])?;
            let (title,content)=answer.split_once('\n').filter(|(_,s)| !s.trim().is_empty())
                .map(|(t,s)|(t.trim_start_matches('#').trim(),s.trim())).unwrap_or(("融合文章",answer));
            let mut root=page(&title.chars().take(80).collect::<String>(),content);
            root["references"]=Value::Array(pair.iter().enumerate().map(|(i,p)|json!({
                "key":req["books"][i]["key"],"version":p["head"],"title":p["title"],"url":p["origin"]["url"]
            })).collect());
            root["session"]=req["session"].clone();
            pages.push(root);
            pages.len()-1
        }
        "saveBranch" => {
            let p=&pages[id];
            if p["parent"].is_null() { return Err("本文已在书库".into()); }
            let saved_key=json!([p["scrollKey"],p["positionId"],head(p)]);
            if let Some(existing)=pages.iter().position(|n| n["savedFrom"]==saved_key) {
                existing
            } else {
                let mut saved=page(p["title"].as_str().unwrap_or("研究笔记"),body(p));
                for field in ["evidence","direct","searchOnly"] {
                    if !p[field].is_null() { saved[field]=p[field].clone(); }
                }
                saved["savedFrom"]=saved_key;
                saved["tags"]=labels(&req["tags"]);
                if let Some(marks)=curation::current(p).as_array() {
                    saved["versions"][0]["marks"]=json!(marks);
                }
                pages.push(saved);
                pages.len()-1
            }
        }
        "tags" => {
            let tags = if req["taskId"].is_string() {
                if pages[id]["tags"].as_array().is_some_and(|a| !a.is_empty()) { return Ok(()); }
                let generated:Value=serde_json::from_str(req["analysis"]["content"].as_str().unwrap_or("").trim())?;
                let mut tags=labels(&generated);
                if tags==json!([]) { return Err("没有生成可用标签".into()); }
                tags.as_array_mut().unwrap().truncate(3);
                tags
            } else { labels(&req["tags"]) };
            pages[id]["tags"]=tags;
            id
        }
        "import" => {
            let source = &req["origin"];
            let key = source["key"].as_str().filter(|v| !v.is_empty()).ok_or("缺少来源标识")?;
            if let Some(existing) = pages.iter().position(|p| p["origin"]["key"] == key) {
                if req["tags"].is_array() && labels(&req["tags"])!=json!([]) {
                    pages[existing]["tags"]=labels(&req["tags"]);
                }
                if !req["implicit"].as_bool().unwrap_or(false) {
                    pages[existing]["hideNotesThrough"]=req["askedAt"].clone();
                }
                existing
            } else {
                let title = req["title"].as_str().ok_or("缺少标题")?;
                let text = req["text"].as_str().unwrap_or("").trim();
                if text.is_empty() { return Err("未获取到正文".into()); }
                let mut root = page(title,text);
                root["origin"] = source.clone();
                if req["approved"].as_array().is_some_and(|v| !v.is_empty()) {
                    root["comments"]=req["approved"].clone();
                }
                root["tags"] = labels(&req["tags"]);
                pages.push(root);
                pages.len()-1
            }
        }
        "openTask" => pages.iter().position(|p| contains_result(p,req["resultId"].as_str().unwrap_or("")))
            .ok_or("结果已删除")?,
        "open" => req["id"].as_u64().ok_or("页面不存在")? as usize,
        "new" | "edit" => {
            let content = req["text"].as_str().ok_or("缺少正文")?.trim();
            if content.is_empty() { return Err("请写下第一句话".into()); }
            if op == "new" {
                let title = content.lines().next().unwrap().chars().take(26).collect::<String>();
                pages.push(page(&title,content));
                pages.len()-1
            } else {
                if content == body(&pages[id]) { return Ok(()); }
                if curation::current(&pages[id]).as_array().is_some_and(|a|!a.is_empty()) {
                    return Err("请在整理模式中修改有标记的文章".into());
                }
                revise(&mut pages[id],content,Value::Null);
                id
            }
        }
        "search" => {
            let question = req["question"].as_str().ok_or("请填写问题")?;
            let mut root = research::article(question,req)?;
            root["question"] = json!(question);
            root["session"] = req["session"].clone();
            pages.push(root);
            pages.len()-1
        }
        "research" | "summary" => {
            let p = &pages[id];
            let (part,end) = selection(body(p),req)?;
            let question = req["question"].as_str().unwrap_or("").trim();
            let title = if question.is_empty() { part } else { question };
            let mut child = research::article(title,req)?;
            child["askedAt"] = req["askedAt"].clone();
            child["parent"] = json!(id);
            child["base"] = json!(head(p));
            child["quote"] = json!(part);
            child["question"] = json!(question);
            child["anchor"] = json!(end);
            child["focusStart"] = json!(body(p)[..end-part.len()].encode_utf16().count());
            pages.push(child);
            pages.len()-1
        }
        "setSummary" => {
            let index=if let Some(key)=req["summaryKey"].as_str() { resolve(pages,key)? } else { id };
            let p=&pages[index];
            if p["summary"]!=true { return Err("请选择摘要".into()); }
            let parent=p["parent"].as_u64().ok_or("没有上页")? as usize;
            if index!=id && (parent!=id || p["head"]!=req["summaryVersion"]) {
                return Err("摘要已变化，请重新查看".into());
            }
            if pages[parent]["head"]!=p["base"] { return Err("原文已修改，请重新生成摘要".into()); }
            let excerpt=curation::material(p,req)?;
            let entry=json!({"text":excerpt,"base":p["base"]});
            let stack=&mut pages[parent]["abstracts"];
            if stack.is_null() { *stack=json!([]); }
            let list=stack.as_array_mut().unwrap();
            if list.last()!=Some(&entry) { list.push(entry); }
            parent
        }
        "undoSummary" => {
            let stack=pages[id]["abstracts"].as_array_mut().ok_or("没有摘要")?;
            stack.pop().ok_or("没有可撤销的摘要")?;
            id
        }
        "commentMerge" => {
            let p=&pages[id];
            let approved=p["comments"].as_array().filter(|v| !v.is_empty()).ok_or("没有已采纳评论")?;
            let excerpt=approved.iter().filter_map(|v| v["text"].as_str()).collect::<Vec<_>>().join("\n\n");
            let addition=format!("\n\n读者讨论\n\n{}",research::answer(&req["analysis"])?);
            let source=json!({"start":body(p).encode_utf16().count(),"length":addition.encode_utf16().count(),
                "excerpt":excerpt,"comments":true});
            let end=body(p).len();
            curation::replace(&mut pages[id],end,end,&addition,source)?;
            id
        }
        "adopt" => {
            let p = &pages[id];
            let parent = p["parent"].as_u64().ok_or("没有上页")? as usize;
            let base = &pages[parent];
            if p["base"] != base["head"] {
                return Err("上页已经修改。为保护现有内容，请回到上页重新选择研究位置".into());
            }
            let part=curation::material(p,req)?;
            let (begin,end,target)=research::paragraph(base,p)?;
            let replacement=research::answer(&req["analysis"])?;
            if target==replacement { return Err("模型未改变目标段落，未写入新版本".into()); }
            let start=body(base)[..begin].encode_utf16().count();
            let length=replacement.encode_utf16().count();
            let source = json!({"page":id,"version":head(p),"excerpt":part,
                "start":start,"length":length});
            curation::replace(&mut pages[parent],begin,end,replacement,source)?;
            parent
        }
        "undo" => {
            let p = &pages[id];
            let previous = p["versions"][head(p)]["previous"].as_u64().ok_or("没有可撤销的修改")?;
            pages[id]["head"] = json!(previous);
            id
        }
        _ => return Err("未知操作".into())
    };
    if target >= pages.len() { return Err("页面不存在".into()); }
    if pages.len() > count { pages[target]["scrollKey"] = json!(next_key); }
    state["current"] = json!(target);
    state["epoch"] = json!(state["epoch"].as_u64().unwrap()+1);
    Ok(())
}

fn run_encoded(db: &mut Connection, req: &Value) -> Result<String> {
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    tx.execute_batch("CREATE TABLE IF NOT EXISTS notebook(id INTEGER PRIMARY KEY, snapshot TEXT NOT NULL)")?;
    // The persisted snapshot is already the exact UniFFI response. Leave old
    // notebooks on the migration path, including its transactional rewrite.
    if req["op"]=="read" && req["plan"]!=true && req["taskId"].is_null() && req["preview"].is_null() {
        let current:Option<String>=tx.query_row(
            "SELECT (SELECT snapshot FROM notebook WHERE id=1 AND json_extract(snapshot,'$.schema')=2)",
            [], |r|r.get(0))?;
        if let Some(encoded)=current {
            tx.commit()?;
            return Ok(encoded);
        }
    }
    let snapshot: Option<String> = tx.query_row("SELECT (SELECT snapshot FROM notebook WHERE id=1)",[],|r|r.get(0))?;
    let mut state = match snapshot {
        Some(s) => serde_json::from_str(&s)?,
        None => initial()
    };
    let migrated = migrate(&mut state);
    let mut input = req.clone();
    let background = req["taskId"].as_str();
    let previous = state["current"].clone();
    let epoch = state["epoch"].clone();
    let old_count = state["pages"].as_array().unwrap().len();
    if let Some(task) = background {
        if !matches!(req["op"].as_str(), Some("tidy" | "rewrite" | "search" | "combine" | "research" | "summary" | "adopt" | "tags" | "commentMerge")) {
            return Err("不支持后台修改正文".into());
        }
        let pages = state["pages"].as_array().unwrap();
        if pages.iter().any(|p| contains_result(p,task)) { return Ok(state.to_string()); }
        if req["op"] != "search" && req["op"]!="combine" && req["preview"].is_null() {
            let key = req["sourceKey"].as_str().ok_or("缺少来源书页")?;
            let index = resolve(pages,key)?;
            if req["op"]=="tags" && pages[index]["tags"].as_array().is_some_and(|a| !a.is_empty()) {
                return Ok(json!({"skip":true}).to_string());
            }
            if pages[index]["head"] != req["sourceVersion"] { return Err("原书页已有修改，请重新选取".into()); }
            state["current"] = json!(index);
        }
        input["epoch"] = epoch.clone();
    }
    let req = &input;
    // A preview participates in planning without being persisted. Only the
    // successful commit stores the source and first child in one transaction.
    if !req["preview"].is_null() {
        if req["op"] != "research" && req["op"] != "summary" {
            return Err("当前操作不支持临时阅读".into());
        }
        let mut import = req["preview"].clone();
        import["op"] = json!("import");
        import["implicit"]=json!(true);
        import["epoch"] = req["epoch"].clone();
        apply(&mut state,&import)?;
        state["epoch"] = req["epoch"].clone();
        let index = state["current"].as_u64().unwrap() as usize;
        if body(&state["pages"][index]) != req["preview"]["text"].as_str().unwrap_or("") {
            return Err("入库后的正文已变化，请重新选取".into());
        }
    }
    if req["plan"] == true { return Ok(research::plan(&state,req)?.to_string()); }
    apply(&mut state,req)?;
    if let Some(task) = background {
        let index = state["current"].as_u64().unwrap() as usize;
        if req["op"]=="tags" {
            state["pages"][index]["tagTask"] = json!(task);
        } else if matches!(req["op"].as_str(),Some("adopt"|"commentMerge"|"tidy"|"rewrite")) {
            let version = head(&state["pages"][index]);
            state["pages"][index]["versions"][version]["taskId"]=json!(task);
        } else {
            state["pages"][index]["taskId"] = json!(task);
        }
        for i in old_count..=index {
            state["pages"][i]["scrollKey"] = json!(format!("task:{task}:{i}"));
        }
        // Appending pages or versions never changes the foreground page identity.
        if !previous.is_null() { state["current"] = previous; }
        state["epoch"] = epoch;
    }
    let encoded=state.to_string();
    if migrated || req["op"] != "read" {
        tx.execute("INSERT OR REPLACE INTO notebook VALUES (1,?1)",[&encoded])?;
    }
    tx.commit()?;
    if background.is_some() && req["compact"]==true {
        let tag = state["pages"].as_array().unwrap().iter().skip(old_count)
            .find(|p| p["parent"].is_null()).map(|p|json!({"sourceKey":p["scrollKey"],"sourceVersion":p["head"],
                "merge":p["comments"].is_array()}));
        return Ok(json!({"saved":true,"tag":tag}).to_string());
    }
    Ok(encoded)
}

#[uniffi::export]
pub fn dispatch(path: String, request: String) -> String {
    let result = (|| -> Result<String> {
        run_encoded(&mut Connection::open(path)?, &serde_json::from_str(&request)?)
    })();
    result.unwrap_or_else(|e|json!({"error":e.to_string()}).to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn run(db:&mut Connection,req:&Value)->Result<Value> {
        Ok(serde_json::from_str(&run_encoded(db,req)?)?)
    }

    #[test]
    fn read_reuses_the_persisted_response_and_migrates_old_data() {
        let mut db=Connection::open_in_memory().unwrap();
        let read=json!({"op":"read"});
        assert_eq!(run(&mut db,&read).unwrap(),initial());
        let written=run_encoded(&mut db,&json!({"op":"new","text":"文章📕","epoch":0})).unwrap();
        assert_eq!(run_encoded(&mut db,&read).unwrap(),written);
        db.execute("UPDATE notebook SET snapshot=?1",[r#"{"pages":[],"current":null,"epoch":0}"#]).unwrap();
        assert_eq!(run(&mut db,&read).unwrap(),initial());
        assert_eq!(run(&mut db,&read).unwrap(),initial());
    }

    #[test]
    fn utf16_boundaries() {
        assert_eq!(offset("书📖页",3).unwrap(),7);
        assert!(offset("书📖页",2).is_err());
    }

    #[test]
    fn background_result_tracks_source_across_navigation() {
        let mut db=Connection::open_in_memory().unwrap();
        run(&mut db,&json!({"op":"new","epoch":0,"text":"原文内容"})).unwrap();
        let mut task=json!({"op":"research","whole":true,"sourceKey":"revision:0","sourceVersion":0,
            "taskId":"job","question":"解释背景","plan":true,"epoch":1});
        run(&mut db,&json!({"op":"new","epoch":1,"text":"别的书页"})).unwrap();
        let plan=run(&mut db,&task).unwrap();
        let input=plan["messages"][1]["content"].as_str().unwrap();
        assert!(input.contains("解释背景") && input.contains("原文内容") && !input.contains("别的书页"));
        task["op"]=json!("summary");
        task["plan"]=json!(false);
        task["analysis"]=json!({"content":"摘要"});
        let done=run(&mut db,&task).unwrap();
        assert_eq!(done["current"],1);
        assert_eq!(done["pages"][2]["parent"],0);
        assert_eq!(done["epoch"],2);
        assert_eq!(run(&mut db,&task).unwrap(),done);
        run(&mut db,&json!({"op":"open","id":0,"epoch":2})).unwrap();
        run(&mut db,&json!({"op":"edit","epoch":3,"text":"新版本"})).unwrap();
        task["taskId"]=json!("another");
        assert!(run(&mut db,&task).is_err());
    }

    #[test]
    fn preview_only_persists_with_successful_child() {
        let mut db=Connection::open_in_memory().unwrap();
        let mut req=json!({"op":"summary","whole":true,"epoch":0,"plan":true,
            "preview":{"origin":{"key":"zhihu:answer:123"},"title":"标题","text":"原始文字"}});
        assert!(run(&mut db,&req).unwrap()["messages"].is_array());
        req["plan"]=json!(false);
        assert!(run(&mut db,&req).is_err());
        assert_eq!(run(&mut db,&json!({"op":"read"})).unwrap()["pages"],json!([]));
        req["analysis"]=json!({"content":"文章要点"});
        let result=run(&mut db,&req).unwrap();
        assert_eq!(result["pages"][1]["parent"],0);
        assert_eq!(result["pages"][0]["original"],"原始文字");
        assert_eq!(result["epoch"],1);
    }

    #[test]
    fn delete_remaps_sources_and_preserves_children() {
        let mut state = branch();
        let child = state["pages"][1].clone();
        state["pages"].as_array_mut().unwrap().push(child);
        revise(&mut state["pages"][0],"融合",json!({"page":2}));
        apply(&mut state,&json!({"op":"delete","epoch":1})).unwrap();
        assert_eq!(state["pages"][0]["versions"][1]["source"]["page"],1);
        delete_page(&mut state,0,false).unwrap();
        assert!(state["pages"][0]["parent"].is_null());
        assert_eq!(state["current"],0);
        let mut tree = branch();
        delete_page(&mut tree,0,true).unwrap();
        assert_eq!(tree["pages"],json!([]));
        assert!(tree["current"].is_null());
    }

    #[test]
    fn combine_preserves_sources_and_rejects_stale_versions() {
        let mut db=Connection::open_in_memory().unwrap();
        for (i,text) in ["一","二"].iter().enumerate() {
            run(&mut db,&json!({"op":"new","text":text,"epoch":i})).unwrap();
        }
        let mut req=json!({"op":"combine","taskId":"ab","books":[{"key":"revision:0","version":0},{"key":"revision:1","version":0}],"analysis":{"content":"比较\\n综合观点"}});
        let result=run(&mut db,&req).unwrap();
        assert_eq!(result["current"],1);
        assert_eq!(body(&result["pages"][0]),"一");
        assert_eq!(result["pages"][2]["references"][1]["title"],"二");
        run(&mut db,&json!({"op":"edit","epoch":2,"text":"变更"})).unwrap();
        req["taskId"]=json!("cd");
        assert!(run(&mut db,&req).is_err());
    }

    #[test]
    fn batch_delete_rechecks_every_version_and_preserves_children() {
        let mut s=branch();
        apply(&mut s,&json!({"op":"new","epoch":1,"text":"第二篇"})).unwrap();
        let mut req=json!({"op":"delete","epoch":2,"books":[{"key":"revision:0","version":0},
            {"key":"revision:1","version":1}],"branch":true,"treeSize":2});
        let before=s.clone();
        assert!(apply(&mut s,&req).is_err());
        assert_eq!(s,before);
        req["books"][1]["version"]=json!(0);
        assert!(apply(&mut s,&req).is_err());
        let mut tree=s.clone();
        req["treeSize"]=json!(3);
        apply(&mut tree,&req).unwrap();
        assert_eq!(tree["pages"],json!([]));
        req["branch"]=json!(false);
        apply(&mut s,&req).unwrap();
        assert_eq!(s["pages"].as_array().unwrap().len(),1);
        assert!(s["pages"][0]["parent"].is_null());
        assert_eq!(s["pages"][0]["title"],"研究");
    }

    #[test]
    fn empty_book_and_first_page() {
        let mut s = initial();
        assert_eq!(s["pages"],json!([]));
        assert!(apply(&mut s,&json!({"op":"research","whole":true,"epoch":0})).is_err());
        apply(&mut s,&json!({"op":"new","text":"我的书页","epoch":0})).unwrap();
        assert_eq!(s["current"],0);
        assert!(apply(&mut s,&json!({"op":"research","whole":true,"epoch":1})).is_err());
    }

    #[test]
    fn migration_preserves_links_and_reading_positions() {
        let mut old=json!({"current":2,"pages":[page("old","old"),page("A","A"),page("B","B")]});
        old["pages"][2]["parent"]=json!(1);
        old["pages"][2]["evidence"]=json!({});
        revise(&mut old["pages"][1],"edited",json!({"page":2}));
        assert!(migrate(&mut old));
        assert!(!migrate(&mut old));
        assert_eq!(old["current"],1);
        assert_eq!(old["pages"][1]["positionId"],2);
        assert_eq!(old["pages"][1]["parent"],0);
        assert_eq!(old["pages"][0]["versions"][1]["source"]["page"],1);
    }

    fn branch() -> Value {
        let mut s=initial();
        apply(&mut s,&json!({"op":"new","text":"原文","epoch":0})).unwrap();
        let mut child=page("研究","第一句第二句");
        child["parent"]=json!(0);
        child["base"]=json!(0);
        child["anchor"]=json!(6);
        child["quote"]=json!("原文");
        s["pages"].as_array_mut().unwrap().push(child);
        s["current"]=json!(1);
        s
    }

    #[test]
    fn partial_adoption_is_atomic_and_reversible() {
        let mut s=branch();
        let req=json!({"op":"adopt","start":0,"end":3,"epoch":1,"analysis":{"content":"融合"}});
        apply(&mut s,&req).unwrap();
        assert_eq!(s["pages"][0]["versions"][1]["source"]["excerpt"],"第一句");
        assert!(apply(&mut s,&req).is_err());
        apply(&mut s,&json!({"op":"undo","epoch":2})).unwrap();
        assert_eq!(body(&s["pages"][0]),"原文");
    }

    #[test]
    fn branch_can_be_saved_without_detaching() {
        let mut s=branch();
        apply(&mut s,&json!({"op":"saveBranch","epoch":1,"tags":["研究"]})).unwrap();
        assert_eq!(s["current"],2);
        assert!(s["pages"][2]["parent"].is_null());
        assert_eq!(s["pages"][1]["parent"],0);
        assert_eq!(s["pages"][2]["tags"][0],"研究");
    }

    #[test]
    fn only_approved_comments_enter_versions() {
        let mut db=Connection::open_in_memory().unwrap();
        let root=run(&mut db,&json!({"op":"import","epoch":0,"origin":{"key":"zhihu:answer:1"},
            "title":"标题","text":"原文","approved":[{"text":"已选观点"}],"unapproved":"未选内容"})).unwrap();
        assert!(!root.to_string().contains("未选内容"));
        let mut task=json!({"op":"commentMerge","taskId":"job","sourceKey":"revision:0","sourceVersion":0,"plan":true});
        let plan=run(&mut db,&task).unwrap();
        assert!(plan.to_string().contains("已选观点"));
        task["plan"]=json!(false);
        task["analysis"]=json!({"content":"读者观点"});
        let result=run(&mut db,&task).unwrap();
        assert!(body(&result["pages"][0]).contains("读者观点"));
        assert_eq!(result["pages"][0]["original"],"原文");
    }

    #[test]
    fn automatic_tags_are_separate_from_text() {
        let mut db=Connection::open_in_memory().unwrap();
        run(&mut db,&json!({"op":"new","epoch":0,"text":"自然语言处理"})).unwrap();
        let result=run(&mut db,&json!({"op":"tags","sourceKey":"revision:0","sourceVersion":0,"taskId":"tags",
            "analysis":{"content":"[\"语言\",\"AI\",\"AI\",\"技术\",\"多余\"]"}})).unwrap();
        assert_eq!(result["pages"][0]["tags"],json!(["语言","AI","技术"]));
        assert_eq!(result["pages"][0]["head"],0);
    }

    #[test]
    fn manual_tags_win_over_late_ai() {
        let mut db=Connection::open_in_memory().unwrap();
        run(&mut db,&json!({"op":"new","epoch":0,"text":"原文"})).unwrap();
        let task=json!({"op":"tags","sourceKey":"revision:0","sourceVersion":0,"taskId":"tags",
            "analysis":{"content":"[\"自动\"]"}});
        run(&mut db,&json!({"op":"tags","epoch":1,"tags":["手动","手动"]})).unwrap();
        assert_eq!(run(&mut db,&task).unwrap()["skip"],true);
        let result=run(&mut db,&json!({"op":"read"})).unwrap();
        assert_eq!(result["pages"][0]["tags"],json!(["手动"]));
    }

    #[test]
    fn rename_from_shelf_keeps_current_page_and_body() {
        let mut s=branch();
        apply(&mut s,&json!({"op":"rename","book":"revision:0","epoch":1,"title":"新标题"})).unwrap();
        assert_eq!(s["current"],1);
        assert_eq!(s["pages"][0]["title"],"新标题");
        assert_eq!(s["pages"][1]["parent"],0);
        assert_eq!(body(&s["pages"][0]),"原文");
    }

    #[test]
    fn pin_from_article_checks_parent_and_summary_version() {
        let mut s=branch();
        s["current"]=json!(0);
        s["pages"][1]["summary"]=json!(true);
        s["pages"][1]["scrollKey"]=json!("draft");
        let mut req=json!({"op":"setSummary","epoch":1,"whole":true,"summaryKey":"draft","summaryVersion":3});
        assert!(apply(&mut s,&req).is_err());
        req["summaryVersion"]=json!(0);
        apply(&mut s,&req).unwrap();
        assert_eq!(s["current"],0);
        assert_eq!(s["pages"][0]["abstracts"][0]["text"],"第一句第二句");
        assert_eq!(body(&s["pages"][0]),"原文");
    }

    #[test]
    fn summary_preserves_text_and_offsets() {
        let mut s=branch();
        s["pages"][1]["summary"]=json!(true);
        apply(&mut s,&json!({"op":"setSummary","epoch":1,"whole":true})).unwrap();
        assert_eq!(body(&s["pages"][0]),"原文");
        assert_eq!(s["pages"][0]["head"],0);
        assert_eq!(s["pages"][0]["abstracts"][0]["text"],"第一句第二句");
        apply(&mut s,&json!({"op":"undoSummary","epoch":2})).unwrap();
        assert_eq!(s["pages"][0]["abstracts"],json!([]));
    }

    #[test]
    fn background_adoption_does_not_redirect_or_overwrite() {
        let mut db=Connection::open_in_memory().unwrap();
        let mut state=branch();
        state["pages"][1]["scrollKey"]=json!("child");
        run(&mut db,&json!({"op":"read"})).unwrap();
        db.execute("INSERT INTO notebook VALUES (1,?1)",[state.to_string()]).unwrap();
        let req=json!({"op":"adopt","sourceKey":"child","sourceVersion":0,"taskId":"merge",
            "whole":true,"analysis":{"content":"新内容"}});
        let result=run(&mut db,&req).unwrap();
        assert_eq!(result["current"],1);
        assert_eq!(body(&result["pages"][0]),"新内容");
        assert_eq!(run(&mut db,&req).unwrap(),result);
        let mut other=req.clone();
        other["taskId"]=json!("other");
        assert!(run(&mut db,&other).is_err());
        let opened=run(&mut db,&json!({"op":"openTask","resultId":"merge","epoch":1})).unwrap();
        assert_eq!(opened["current"],0);
        assert!(run(&mut db,&json!({"op":"edit","text":"stale","epoch":2,"expectedHead":0})).is_err());
    }

    #[test]
    fn stale_branch_cannot_overwrite_edits() {
        let mut s=branch();
        apply(&mut s,&json!({"op":"open","id":0,"epoch":1})).unwrap();
        apply(&mut s,&json!({"op":"edit","text":"我的修改","epoch":2})).unwrap();
        apply(&mut s,&json!({"op":"open","id":1,"epoch":3})).unwrap();
        assert!(apply(&mut s,&json!({"op":"adopt","whole":true,"epoch":4})).is_err());
        assert_eq!(body(&s["pages"][0]),"我的修改");
    }
}
