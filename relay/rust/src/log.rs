//! JSON-lines logger, same shape as the Node relay (`{level, msg, ...data}`):
//! info on stdout, warn/error on stderr. Never logs user text.

use std::io::Write;

use serde_json::{Map, Value};

fn emit(level: &str, msg: &str, data: Option<Value>) {
    let mut line = Map::new();
    line.insert("level".into(), Value::from(level));
    line.insert("msg".into(), Value::from(msg));
    if let Some(Value::Object(extra)) = data {
        for (k, v) in extra {
            line.insert(k, v);
        }
    }
    let mut text = crate::js::stringify(&Value::Object(line));
    text.push(b'\n');
    let _ = if level == "info" {
        std::io::stdout().lock().write_all(&text)
    } else {
        std::io::stderr().lock().write_all(&text)
    };
}

pub fn info(msg: &str, data: Option<Value>) {
    emit("info", msg, data);
}

pub fn warn(msg: &str, data: Option<Value>) {
    emit("warn", msg, data);
}

pub fn error(msg: &str, data: Option<Value>) {
    emit("error", msg, data);
}
