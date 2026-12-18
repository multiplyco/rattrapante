//! Private JVM -> Rust encoding, paired with rattrapante.input. Integers and
//! lengths are big endian (DataOutputStream). Decode the entire argument before
//! touching the transaction. No allocations based on unchecked length prefixes.
use super::*;
use am::hydrate::{Map, Value};
use am::iter::Span;
use am::marks::{ExpandMark, UpdateSpansConfig};
use am::{ObjType, ScalarValue};
use std::collections::HashMap;

type Decoded<T> = Result<T, &'static str>;

struct Input<'a>(&'a [u8]);

impl<'a> Input<'a> {
    fn take(&mut self, n: usize) -> Decoded<&'a [u8]> {
        let (head, tail) = self.0.split_at_checked(n).ok_or("Truncated input")?;
        self.0 = tail;
        Ok(head)
    }

    fn byte(&mut self) -> Decoded<u8> {
        Ok(self.take(1)?[0])
    }

    fn count(&mut self) -> Decoded<usize> {
        let n = u32::from_be_bytes(self.take(4)?.try_into().unwrap()) as usize;
        if n > self.0.len() {
            return Err("Invalid input length");
        }
        Ok(n)
    }

    fn bytes(&mut self) -> Decoded<&'a [u8]> {
        let n = self.count()?;
        self.take(n)
    }

    fn heads(&mut self) -> Decoded<Vec<am::ChangeHash>> {
        let mut heads = Vec::new();
        for _ in 0..self.count()? {
            heads.push(am::ChangeHash(self.take(32)?.try_into().unwrap()));
        }
        Ok(heads)
    }

    fn frontier(&mut self) -> Decoded<HashMap<am::Author<'static>, Vec<am::ChangeHash>>> {
        let mut frontier = HashMap::new();
        for _ in 0..self.count()? {
            let author = am::Author::from(self.bytes()?.to_vec());
            if frontier.insert(author, self.heads()?).is_some() {
                return Err("Duplicate author in write frontier");
            }
        }
        self.end()?;
        Ok(frontier)
    }

    fn string(&mut self) -> Decoded<&'a str> {
        std::str::from_utf8(self.bytes()?).map_err(|_| "Invalid UTF-8")
    }

    fn end(&self) -> Decoded<()> {
        if self.0.is_empty() {
            Ok(())
        } else {
            Err("Trailing input")
        }
    }

    fn scalar(&mut self, tag: u8) -> Decoded<ScalarValue> {
        use ScalarValue::*;
        let mut word = || self.take(8).map(|s| s.try_into().unwrap());
        Ok(match tag {
            b'n' => Null,
            b'f' => Boolean(false),
            b't' => Boolean(true),
            b'i' => Int(i64::from_be_bytes(word()?)),
            b'u' => Uint(u64::from_be_bytes(word()?)),
            b'c' => ScalarValue::counter(i64::from_be_bytes(word()?)),
            b'd' => F64(f64::from_be_bytes(word()?)),
            b'm' => Timestamp(i64::from_be_bytes(word()?)),
            b's' => Str(self.string()?.into()),
            b'b' => Bytes(self.bytes()?.to_vec()),
            _ => return Err("Invalid scalar tag"),
        })
    }

    fn map(&mut self, depth: usize) -> Decoded<Map> {
        let mut map = HashMap::new();
        for _ in 0..self.count()? {
            let key = self.string()?.to_owned();
            if map.insert(key, self.value(depth + 1)?).is_some() {
                return Err("Duplicate map key");
            }
        }
        Ok(map.into())
    }

    fn value(&mut self, depth: usize) -> Decoded<Value> {
        if depth > 128 {
            return Err("Value exceeds nesting limit");
        }
        Ok(match self.byte()? {
            b'M' => Value::Map(self.map(depth)?),
            b'L' => {
                let mut items = Vec::new();
                for _ in 0..self.count()? {
                    items.push(self.value(depth + 1)?);
                }
                Value::List(items.into())
            }
            b'T' => Value::text(am::TextEncoding::Utf16CodeUnit, self.string()?),
            tag => Value::Scalar(self.scalar(tag)?),
        })
    }

    fn expand(&mut self) -> Decoded<ExpandMark> {
        match self.byte()? {
            1 => Ok(ExpandMark::None),
            2 => Ok(ExpandMark::Before),
            3 => Ok(ExpandMark::After),
            4 => Ok(ExpandMark::Both),
            _ => Err("Invalid expansion mode"),
        }
    }

    fn spans(&mut self) -> Decoded<(UpdateSpansConfig, Vec<Span>)> {
        let mut config = UpdateSpansConfig::default().with_default_expand(self.expand()?);
        for _ in 0..self.count()? {
            let name = self.string()?;
            config.per_mark_expands.insert(name.into(), self.expand()?);
        }
        let mut spans = Vec::new();
        for _ in 0..self.count()? {
            spans.push(match self.byte()? {
                b'M' => Span::Block(self.map(0)?),
                b'T' => {
                    let text = self.string()?.to_owned();
                    let mut marks = Vec::new();
                    for _ in 0..self.count()? {
                        let name = self.string()?.to_owned();
                        let tag = self.byte()?;
                        marks.push((name, self.scalar(tag)?));
                    }
                    Span::Text {
                        text,
                        marks: (!marks.is_empty())
                            .then(|| std::sync::Arc::new(marks.into_iter().collect())),
                    }
                }
                _ => return Err("Invalid span tag"),
            });
        }
        self.end()?;
        Ok((config, spans))
    }
}

pub(super) fn frontier(
    data: &AMbyteSpan,
) -> Decoded<HashMap<am::Author<'static>, Vec<am::ChangeHash>>> {
    Input(data.into()).frontier()
}

pub(super) fn view_point(data: &AMbyteSpan) -> Decoded<am::ViewPoint> {
    let mut input = Input(data.into());
    let point = am::ViewPoint::new(input.heads()?);
    // Omitted follows the document. An explicit zero count fixes an unmasked view.
    if input.0.is_empty() {
        Ok(point)
    } else {
        Ok(point.with_write_frontier(input.frontier()?.into()))
    }
}

fn decode(data: &AMbyteSpan) -> Decoded<Value> {
    let mut input = Input(data.into());
    let value = input.value(0)?;
    input.end()?;
    Ok(value)
}

#[no_mangle]
pub unsafe extern "C" fn AMrInitRoot(doc: *mut AMdoc, data: AMbyteSpan) -> *mut AMresult {
    match decode(&data) {
        Ok(Value::Map(map)) => to_result(to_doc_mut!(doc).init_root_from_hydrate(&map)),
        Ok(_) => error("Root must be a map"),
        Err(e) => error(e),
    }
}

#[no_mangle]
pub unsafe extern "C" fn AMrPutValue(
    doc: *mut AMdoc,
    obj: *const AMobjId,
    key: AMbyteSpan,
    index: usize,
    insert: bool,
    data: AMbyteSpan,
) -> *mut AMresult {
    let value = match decode(&data) {
        Ok(value) => value,
        Err(e) => return error(e),
    };
    let kind = match value {
        Value::Text(_) => ObjType::Text,
        Value::Map(_) => ObjType::Map,
        Value::List(_) => ObjType::List,
        _ => return error("Expected a composite value"),
    };
    let doc = to_doc_mut!(doc);
    let obj = to_obj_id!(obj);
    if key.is_null() {
        to_result((
            doc.batch_create_object(obj, index, &value, insert),
            index,
            kind,
        ))
    } else {
        let key = to_str!(key);
        to_result((doc.batch_create_object(obj, key, &value, false), key, kind))
    }
}

#[no_mangle]
pub unsafe extern "C" fn AMrCreateBlock(
    doc: *mut AMdoc,
    obj: *const AMobjId,
    index: usize,
    replace: bool,
    data: AMbyteSpan,
) -> *mut AMresult {
    // Validate before allocating (or removing) a marker. A null span requests
    // an empty marker, without encoding a map.
    let value = if data.is_null() {
        None
    } else {
        match decode(&data) {
            Ok(map @ Value::Map(_)) => Some(map),
            Ok(_) => return error("Block must be a map"),
            Err(e) => return error(e),
        }
    };
    let doc = to_doc_mut!(doc);
    let obj = to_obj_id!(obj);
    let result = if replace {
        doc.replace_block(obj, index)
    } else {
        doc.split_block(obj, index)
    };
    if let (Ok(id), Some(map)) = (&result, value) {
        if let Err(e) = doc.update_object(id, &map) {
            return error(e);
        }
    }
    to_result((result, index, ObjType::Map))
}

#[no_mangle]
pub unsafe extern "C" fn AMrUpdateObject(
    doc: *mut AMdoc,
    obj: *const AMobjId,
    data: AMbyteSpan,
) -> *mut AMresult {
    let value = match decode(&data) {
        Ok(value) => value,
        Err(e) => return error(e),
    };
    match to_doc_mut!(doc).update_object(to_obj_id!(obj), &value) {
        Ok(()) => to_result(Ok::<(), am::AutomergeError>(())),
        Err(e) => error(e),
    }
}

#[no_mangle]
pub unsafe extern "C" fn AMrUpdateSpans(
    doc: *mut AMdoc,
    obj: *const AMobjId,
    data: AMbyteSpan,
) -> *mut AMresult {
    match Input((&data).into()).spans() {
        Ok((config, spans)) => {
            to_result(to_doc_mut!(doc).update_spans(to_obj_id!(obj), config, spans))
        }
        Err(e) => error(e),
    }
}
