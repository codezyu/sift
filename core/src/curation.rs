use super::*;

#[derive(Debug, PartialEq)]
pub(super) struct Draft {
    pub text: String,
    pub marks: Vec<Value>,
}

pub(super) fn current(p: &Value) -> &Value {
    &p["versions"][head(p)]["marks"]
}

// Convert sorted, non-overlapping UTF-16 ranges in one pass through the text.
// Byte offsets never come from a model.
fn ranges<'a>(text: &str, entries: &'a Value) -> Result<Vec<(usize,usize,&'a str)>> {
    let mut cursor=0;
    let mut units=0;
    let mut result=Vec::new();
    for entry in entries.as_array().ok_or("标记格式无效")? {
        let kind=entry["kind"].as_str().ok_or("缺少操作")?;
        if !matches!(kind,"keep"|"lock"|"delete") { return Err("标记类型无效".into()); }
        let start=entry["start"].as_u64().ok_or("缺少起点")?;
        let end=entry["end"].as_u64().ok_or("缺少终点")?;
        if start<units || end<=start { return Err("选区重叠或为空，请重新整理".into()); }
        let a=cursor+offset(&text[cursor..],start-units)?;
        let b=a+offset(&text[a..],end-start)?;
        result.push((a,b,kind));
        cursor=b;
        units=end;
    }
    Ok(result)
}

fn append(draft:&mut Draft, value:&str, kind:&str, length:&mut usize) {
    let start=*length;
    *length+=value.encode_utf16().count();
    draft.text.push_str(value);
    if kind!="plain" && *length>start {
        draft.marks.push(json!({"start":start,"end":*length,"kind":kind}));
    }
}

// Only selected material leaves a research page when adopting multiple ranges.
pub(super) fn draft(text:&str, entries:&Value, only:bool) -> Result<Draft> {
    let mut result=Draft{text:String::new(),marks:vec![]};
    let mut cursor=0;
    let mut length=0;
    let mut gap=false;
    let mut selected_end=0;
    for (a,b,kind) in ranges(text,entries)? {
        if !only {
            let mut between=&text[cursor..a];
            if gap { between=between.trim_start_matches(['\r','\n']); }
            append(&mut result,between,"plain",&mut length);
            gap=false;
        }
        if kind=="delete" {
            gap=result.text.is_empty() || result.text.ends_with('\n');
        } else {
            if only && selected_end>0 && a>selected_end {
                let separator=&text[selected_end..a];
                append(&mut result,if separator.trim().is_empty() { separator } else { "\n\n" },"plain",&mut length);
            }
            selected_end=b;
            append(&mut result,&text[a..b],kind,&mut length);
        }
        cursor=b;
    }
    if !only {
        let tail=&text[cursor..];
        if gap && tail.trim().is_empty() && result.text.ends_with('\n') {
            result.text.truncate(result.text.trim_end_matches(['\r','\n']).len());
        } else {
            append(&mut result,if gap {tail.trim_start_matches(['\r','\n'])} else {tail},"plain",&mut length);
        }
    }
    if result.text.trim().is_empty() { return Err("至少保留一段有效文字".into()); }
    Ok(result)
}

pub(super) fn material(p:&Value,req:&Value) -> Result<String> {
    if req["parts"].is_array() {
        Ok(draft(body(p),&req["parts"],true)?.text)
    } else { Ok(selection(body(p),req)?.0.to_owned()) }
}

pub(super) fn save(p:&mut Value,draft:Draft,source:Value) -> Result<()> {
    if draft.text.trim().is_empty() { return Err("正文不能为空".into()); }
    if draft.text==body(p) && current(p).as_array().map(Vec::as_slice).unwrap_or(&[])==draft.marks.as_slice() {
        return Err("没有可应用的改动".into());
    }
    revise(p,&draft.text,source);
    let index=head(p);
    p["versions"][index]["marks"]=Value::Array(draft.marks);
    Ok(())
}

pub(super) fn check_target(p:&Value,a:usize,b:usize) -> Result<()> {
    if current(p).is_null() { return Ok(()); }
    for (start,end,kind) in ranges(body(p),current(p))? {
        if kind=="lock" && start<b && end>a { return Err("目标包含锁定文字，请先在整理模式解锁".into()); }
    }
    Ok(())
}

// A rewrite or adoption can touch just one contiguous region. Unaffected
// highlights follow the text when its UTF-16 offsets move.
pub(super) fn replace(p:&mut Value,a:usize,b:usize,replacement:&str,source:Value) -> Result<()> {
    check_target(p,a,b)?;
    let text=body(p);
    if replacement.trim().is_empty() { return Err("替换文字不能为空".into()); }
    let mut marks=vec![];
    if !current(p).is_null() {
        for (start,end,kind) in ranges(text,current(p))? {
            if start<b && end>a { continue; }
            let before=text[..start].encode_utf16().count();
            let shift=if start>=b { replacement.encode_utf16().count() as isize-text[a..b].encode_utf16().count() as isize } else {0};
            let from=before.checked_add_signed(shift).ok_or("选区已失效")?;
            marks.push(json!({"start":from,"end":from+text[start..end].encode_utf16().count(),"kind":kind}));
        }
    }
    let updated=format!("{}{}{}",&text[..a],replacement,&text[b..]);
    save(p,Draft{text:updated,marks},source)
}

// Model input contains only editable gaps. Locked and retained material is
// inserted locally and never depends on the model reproducing it.
fn split(p:&Value,req:&Value) -> Result<(Vec<String>,Vec<(String,String)>)> {
    if !current(p).is_null() {
        let incoming=ranges(body(p),&req["marks"])?;
        for (a,b,kind) in ranges(body(p),current(p))? {
            if kind!="lock" { continue; }
            let mut covered=a;
            for &(start,end,action) in &incoming {
                if action=="lock" && start<=covered && end>covered { covered=end; }
            }
            if covered<b { return Err("请先应用解锁标记，再进行 AI 整理".into()); }
        }
    }
    let clean=draft(body(p),&req["marks"],false)?;
    let mut gaps=Vec::new();
    let mut fixed=Vec::new();
    // Keep a separate response ID for each paragraph, even when several
    // adjacent paragraphs are editable. Preserve separators on-device.
    fn gap(value:&str, gaps:&mut Vec<String>, fixed:&mut Vec<(String,String)>) {
        let mut cursor=0;
        for (i,_) in value.match_indices('\n') {
            if !value[cursor..i].trim().is_empty() && !value[i+1..].trim_start().is_empty() {
                gaps.push(value[cursor..i].to_owned());
                fixed.push(("\n".into(),"plain".into()));
                cursor=i+1;
            }
        }
        gaps.push(value[cursor..].to_owned());
    }
    let mut cursor=0;
    let kept=Value::Array(clean.marks);
    for (a,b,kind) in ranges(&clean.text,&kept)? {
        gap(&clean.text[cursor..a],&mut gaps,&mut fixed);
        fixed.push((clean.text[a..b].to_string(),kind.to_string()));
        cursor=b;
    }
    gap(&clean.text[cursor..],&mut gaps,&mut fixed);
    Ok((gaps,fixed))
}

pub(super) fn editable(p:&Value,req:&Value) -> Result<Value> {
    let (gaps,_)=split(p,req)?;
    let parts:Vec<_>=gaps.iter().enumerate().filter(|(_,g)|!g.trim().is_empty())
        .map(|(id,g)|json!({"id":id,"text":g.trim()})).collect();
    if parts.is_empty() { return Err("没有需要 AI 改写的普通段落，请直接保存".into()); }
    Ok(Value::Array(parts))
}

pub(super) fn tidy(p:&Value,req:&Value) -> Result<Draft> {
    let (gaps,fixed)=split(p,req)?;
    let raw=research::answer(&req["analysis"])?;
    let raw=raw.trim_start_matches("\x60\x60\x60json").trim_start_matches("\x60\x60\x60").trim_end_matches("\x60\x60\x60").trim();
    let values:Value=serde_json::from_str(raw).map_err(|_|"整理结果格式不完整，未改动原文")?;
    let mut updates=std::collections::BTreeMap::new();
    for item in values.as_array().ok_or("整理结果格式错误")? {
        let id=item["id"].as_u64().ok_or("缺少段落编号")? as usize;
        let value=item["text"].as_str().unwrap_or("").trim();
        if value.is_empty() || updates.insert(id,value).is_some() { return Err("无效段落，未修改正文".into()); }
    }
    let mut out=Draft{text:String::new(),marks:vec![]};
    let mut length=0;
    for (i,gap) in gaps.iter().enumerate() {
        if gap.trim().is_empty() { append(&mut out,gap,"plain",&mut length); }
        else {
            let replacement=updates.remove(&i).ok_or("模型遗漏段落，未修改正文")?;
            append(&mut out,&gap[..gap.len()-gap.trim_start().len()],"plain",&mut length);
            append(&mut out,replacement,"plain",&mut length);
            append(&mut out,&gap[gap.trim_end().len()..],"plain",&mut length);
        }
        if let Some((text,kind))=fixed.get(i) { append(&mut out,text,kind,&mut length); }
    }
    if !updates.is_empty() { return Err("模型返回未知段落，未修改正文".into()); }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn marks() -> Value {
        json!([{"start":0,"end":3,"kind":"keep"},{"start":5,"end":6,"kind":"delete"},
            {"start":8,"end":9,"kind":"lock"}])
    }

    #[test]
    fn curate_without_rewriting_or_splitting_emoji() {
        let text="甲📚\n\n乙\n\n丙\n\n丁";
        let result=draft(text,&marks(),true).unwrap();
        assert_eq!(result.text,"甲📚\n\n丙");
        assert_eq!(result.marks[1]["start"],5);
        assert_eq!(draft(text,&marks(),false).unwrap().text,"甲📚\n\n丙\n\n丁");
        assert!(draft(text,&json!([{"start":0,"end":2,"kind":"keep"}]),true).is_err());
        assert!(draft("内容",&json!([{"start":0,"end":2,"kind":"delete"}]),false).is_err());
    }

    #[test]
    fn ai_only_receives_editable_gaps_and_cannot_drop_locks() {
        let p=page("标题","甲📚\n\n乙\n\n丙\n\n丁");
        let mut req=json!({"marks":marks()});
        assert_eq!(editable(&p,&req).unwrap(),json!([{"id":2,"text":"丁"}]));
        req["analysis"]=json!({"content":"[]"});
        assert!(tidy(&p,&req).is_err());
        req["analysis"]=json!({"content":"[{\"id\":2,\"text\":\"改写\"}]"});
        let result=tidy(&p,&req).unwrap();
        assert_eq!(result.text,"甲📚\n\n丙\n\n改写");
        assert_eq!(result.marks[1]["kind"],"lock");
    }

    #[test]
    fn missing_paragraph_aborts_entire_rewrite() {
        let p=page("文","一段\n\n二段");
        let req=json!({"marks":[],"analysis":{"content":"[{\"id\":0,\"text\":\"修改一段\"}]"}});
        assert_eq!(editable(&p,&req).unwrap().as_array().unwrap().len(),2);
        assert!(tidy(&p,&req).is_err());
    }

    #[test]
    fn active_locks_cannot_be_omitted_from_ai_plan() {
        let mut p=page("标题","第一行\n第二行\n第三行");
        let ranges=json!([{"start":4,"end":7,"kind":"delete"}]);
        assert_eq!(draft(body(&p),&ranges,false).unwrap().text,"第一行\n第三行");
        p["versions"][0]["marks"]=json!([{"start":0,"end":3,"kind":"lock"}]);
        assert!(editable(&p,&json!({"marks":[]})).is_err());
    }

    #[test]
    fn undo_and_stale_writes() {
        let mut state=initial();
        apply(&mut state,&json!({"op":"new","epoch":0,"text":"甲📚\n\n乙\n\n丙\n\n丁"})).unwrap();
        apply(&mut state,&json!({"op":"curate","epoch":1,"expectedHead":0,"marks":marks(),"only":true})).unwrap();
        assert!(apply(&mut state,&json!({"op":"replace","epoch":2,"start":5,"end":6,"text":"覆盖"})).is_err());
        assert!(apply(&mut state,&json!({"op":"curate","epoch":2,"expectedHead":0,"marks":[]})).is_err());
        let p=&mut state["pages"][0];
        replace(p,0,"甲📚".len(),"一二三四",Value::Null).unwrap();
        assert_eq!(current(p)[0]["start"],6);
        apply(&mut state,&json!({"op":"undo","epoch":2})).unwrap();
        apply(&mut state,&json!({"op":"undo","epoch":3})).unwrap();
        assert_eq!(body(&state["pages"][0]),"甲📚\n\n乙\n\n丙\n\n丁");
    }

    #[test]
    fn partial_adoption_never_sends_unselected_text() {
        let mut state=initial();
        let parent=page("上页","原文");
        let mut child=page("研究","甲📚\n\n乙\n\n丙\n\n丁");
        child["parent"]=json!(0);
        child["base"]=json!(0);
        child["anchor"]=json!(6);
        child["quote"]=json!("原文");
        state["pages"]=json!([parent,child]);
        state["current"]=json!(1);
        let req=json!({"op":"adopt","epoch":0,"parts":marks()});
        let plan=research::plan(&state,&req).unwrap();
        let data:Value=serde_json::from_str(plan["messages"][1]["content"].as_str().unwrap()).unwrap();
        assert_eq!(data["material"],"甲📚\n\n丙");
        assert!(!plan.to_string().contains('丁'));
        state["pages"][0]["versions"][0]["marks"]=json!([{"start":0,"end":2,"kind":"lock"}]);
        assert!(research::plan(&state,&req).is_err());
    }
}
