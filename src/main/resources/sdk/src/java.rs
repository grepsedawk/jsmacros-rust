// SPDX-License-Identifier: MIT

use crate::{decode_bytes, encode, FromValue};
use std::collections::HashMap;
use std::fmt;
use std::hash::Hash;
use std::sync::Arc;

pub struct Java;

#[derive(Clone, Debug)]
pub enum Value {
    Null,
    Bool(bool),
    Int(i32),
    Long(i64),
    Float(f32),
    Double(f64),
    String(String),
    Object(JavaObject),
}

#[derive(Clone, Debug)]
pub struct JavaObject(Arc<Handle>);

#[derive(Debug)]
struct Handle(u64);

impl Drop for Handle {
    fn drop(&mut self) {
        crate::release(self.0);
    }
}

pub trait IntoArgs {
    fn to_values(self) -> Vec<Value>;
}

impl IntoArgs for () {
    fn to_values(self) -> Vec<Value> {
        Vec::new()
    }
}

impl IntoArgs for &[Value] {
    fn to_values(self) -> Vec<Value> {
        self.to_vec()
    }
}

impl<const N: usize> IntoArgs for &[Value; N] {
    fn to_values(self) -> Vec<Value> {
        self.to_vec()
    }
}

impl<const N: usize> IntoArgs for [Value; N] {
    fn to_values(self) -> Vec<Value> {
        self.into_iter().collect()
    }
}

impl IntoArgs for Vec<Value> {
    fn to_values(self) -> Vec<Value> {
        self
    }
}

macro_rules! tuple_into_args {
    ($($name:ident : $idx:tt),+ $(,)?) => {
        impl<$($name: Into<Value>),+> IntoArgs for ($($name,)+) {
            fn to_values(self) -> Vec<Value> {
                vec![$(self.$idx.into()),+]
            }
        }
    };
}

tuple_into_args!(A: 0);
tuple_into_args!(A: 0, B: 1);
tuple_into_args!(A: 0, B: 1, C: 2);
tuple_into_args!(A: 0, B: 1, C: 2, D: 3);
tuple_into_args!(A: 0, B: 1, C: 2, D: 3, E: 4);
tuple_into_args!(A: 0, B: 1, C: 2, D: 3, E: 4, F: 5);
tuple_into_args!(A: 0, B: 1, C: 2, D: 3, E: 4, F: 5, G: 6);
tuple_into_args!(A: 0, B: 1, C: 2, D: 3, E: 4, F: 5, G: 6, H: 7);
tuple_into_args!(A: 0, B: 1, C: 2, D: 3, E: 4, F: 5, G: 6, H: 7, I: 8);
tuple_into_args!(A: 0, B: 1, C: 2, D: 3, E: 4, F: 5, G: 6, H: 7, I: 8, J: 9);
tuple_into_args!(A: 0, B: 1, C: 2, D: 3, E: 4, F: 5, G: 6, H: 7, I: 8, J: 9, K: 10);
tuple_into_args!(A: 0, B: 1, C: 2, D: 3, E: 4, F: 5, G: 6, H: 7, I: 8, J: 9, K: 10, L: 11);

pub(crate) fn request(method: &str, args: &[&str]) -> Result<Value, String> {
    let wire = crate::try_call(method, args)?
        .ok_or_else(|| format!("{method}: missing encoded result"))?;
    Value::from_wire(&wire).map_err(|error| format!("{method}: {error}"))
}

pub(crate) fn unwrap<T>(result: Result<T, String>) -> T {
    result.unwrap_or_else(|error| panic!("JsMacros {error}"))
}

fn invoke(method: &str, prefix: &[&str], args: &[Value]) -> Result<Value, String> {
    let values: Vec<String> = args.iter().map(Value::wire).collect();
    let mut wire_args = Vec::with_capacity(prefix.len() + values.len());
    wire_args.extend_from_slice(prefix);
    wire_args.extend(values.iter().map(String::as_str));
    request(method, &wire_args)
}

impl Java {
    pub fn root(name: &str) -> Value {
        unwrap(Self::try_root(name))
    }

    pub fn try_root(name: &str) -> Result<Value, String> {
        request("Java.root", &[name])
    }

    pub fn roots() -> Vec<String> {
        unwrap(Self::try_roots())
    }

    pub fn try_roots() -> Result<Vec<String>, String> {
        match request("Java.roots", &[])? {
            Value::String(names) => Ok(names.lines().map(str::to_owned).collect()),
            _ => Err("Java.roots: expected a string".into()),
        }
    }

    pub fn class(name: &str) -> Value {
        unwrap(Self::try_class(name))
    }

    pub fn try_class(name: &str) -> Result<Value, String> {
        request("Java.class", &[name])
    }

    pub fn array(component: &str, args: impl IntoArgs) -> Value {
        unwrap(Self::try_array(component, args))
    }

    pub fn try_array(component: &str, args: impl IntoArgs) -> Result<Value, String> {
        let values = args.to_values();
        invoke("Java.array", &[component], &values)
    }

    pub fn list(args: impl IntoArgs) -> Value {
        unwrap(Self::try_list(args))
    }

    pub fn try_list(args: impl IntoArgs) -> Result<Value, String> {
        let values = args.to_values();
        invoke("Java.list", &[], &values)
    }

    pub fn set_of(args: impl IntoArgs) -> Value {
        unwrap(Self::try_set_of(args))
    }

    pub fn try_set_of(args: impl IntoArgs) -> Result<Value, String> {
        let values = args.to_values();
        invoke("Java.setOf", &[], &values)
    }

    pub fn map<K: Into<Value>, V: Into<Value>>(
        pairs: impl IntoIterator<Item = (K, V)>,
    ) -> Value {
        unwrap(Self::try_map(pairs))
    }

    pub fn try_map<K: Into<Value>, V: Into<Value>>(
        pairs: impl IntoIterator<Item = (K, V)>,
    ) -> Result<Value, String> {
        let mut values = Vec::new();
        for (key, value) in pairs {
            values.push(key.into());
            values.push(value.into());
        }
        invoke("Java.map", &[], &values)
    }

    pub fn bytes(bytes: &[u8]) -> Value {
        unwrap(Self::try_bytes(bytes))
    }

    pub fn try_bytes(bytes: &[u8]) -> Result<Value, String> {
        const HEX: &[u8; 16] = b"0123456789abcdef";
        let mut hex = String::with_capacity(bytes.len() * 2);
        for &byte in bytes {
            hex.push(HEX[(byte >> 4) as usize] as char);
            hex.push(HEX[(byte & 15) as usize] as char);
        }
        request("Java.bytes", &[&hex])
    }
}

impl Value {
    pub(crate) fn wire(&self) -> String {
        match self {
            Self::Null => "n".into(),
            Self::Bool(value) => format!("b{value}"),
            Self::Int(value) => format!("i{value}"),
            Self::Long(value) => format!("j{value}"),
            Self::Float(value) => format!("f{}", float_wire(f64::from(*value))),
            Self::Double(value) => format!("d{}", float_wire(*value)),
            Self::String(value) => format!("s{value}"),
            Self::Object(value) => format!("h{}", value.0 .0),
        }
    }

    pub(crate) fn from_wire(wire: &str) -> Result<Self, String> {
        let invalid = || format!("invalid Java value {wire:?}");
        if wire == "n" {
            return Ok(Self::Null);
        }
        let (tag, value) = wire.split_at_checked(1).ok_or_else(invalid)?;
        match tag {
            "b" => value.parse().map(Self::Bool).map_err(|_| invalid()),
            "i" => value.parse().map(Self::Int).map_err(|_| invalid()),
            "j" => value.parse().map(Self::Long).map_err(|_| invalid()),
            "f" => value.parse().map(Self::Float).map_err(|_| invalid()),
            "d" => value.parse().map(Self::Double).map_err(|_| invalid()),
            "s" => Ok(Self::String(value.into())),
            "h" => value
                .parse()
                .map(|id| Self::Object(JavaObject(Arc::new(Handle(id)))))
                .map_err(|_| invalid()),
            _ => Err(invalid()),
        }
    }

    pub fn is_null(&self) -> bool {
        matches!(self, Self::Null)
    }

    pub fn as_bool(&self) -> Option<bool> {
        match self {
            Self::Bool(value) => Some(*value),
            _ => None,
        }
    }

    pub fn as_i32(&self) -> Option<i32> {
        match self {
            Self::Int(value) => Some(*value),
            _ => None,
        }
    }

    pub fn as_i64(&self) -> Option<i64> {
        match self {
            Self::Int(value) => Some(i64::from(*value)),
            Self::Long(value) => Some(*value),
            _ => None,
        }
    }

    pub fn as_f32(&self) -> Option<f32> {
        match self {
            Self::Float(value) => Some(*value),
            _ => None,
        }
    }

    pub fn as_f64(&self) -> Option<f64> {
        match self {
            Self::Float(value) => Some(f64::from(*value)),
            Self::Double(value) => Some(*value),
            _ => None,
        }
    }

    pub fn as_str(&self) -> Option<&str> {
        match self {
            Self::String(value) => Some(value),
            _ => None,
        }
    }

    pub fn str_or<'a>(&'a self, default: &'a str) -> &'a str {
        self.as_str().unwrap_or(default)
    }

    pub fn str_or_empty(&self) -> &str {
        self.as_str().unwrap_or("")
    }

    pub fn bool_or(&self, default: bool) -> bool {
        self.as_bool().unwrap_or(default)
    }

    pub fn i32_or(&self, default: i32) -> i32 {
        self.as_i32().unwrap_or(default)
    }

    pub fn i64_or(&self, default: i64) -> i64 {
        self.as_i64().unwrap_or(default)
    }

    pub fn f64_or(&self, default: f64) -> f64 {
        self.as_f64().unwrap_or(default)
    }

    pub fn contains(&self, pattern: &str) -> bool {
        self.as_str().is_some_and(|s| s.contains(pattern))
    }

    pub fn to_java_string(&self) -> String {
        match self {
            Self::Null => "null".into(),
            Self::Bool(v) => v.to_string(),
            Self::Int(v) => v.to_string(),
            Self::Long(v) => v.to_string(),
            Self::Float(v) => v.to_string(),
            Self::Double(v) => v.to_string(),
            Self::String(v) => v.clone(),
            Self::Object(_) => self.call("toString", ()).str_or_empty().to_owned(),
        }
    }

    pub fn handle_id(&self) -> Option<u64> {
        match self {
            Self::Object(value) => Some(value.0 .0),
            _ => None,
        }
    }

    pub fn is_instance(&self, class_name: &str) -> bool {
        unwrap(self.try_is_instance(class_name))
    }

    pub fn try_is_instance(&self, class_name: &str) -> Result<bool, String> {
        if self.is_null() {
            return Ok(false);
        }
        match request("Java.instanceof", &[&self.wire(), class_name])? {
            Self::Bool(value) => Ok(value),
            other => Err(format!("Java.instanceof: expected bool, got {other:?}")),
        }
    }

    pub fn index(&self, key: impl Into<Value>) -> Value {
        unwrap(self.try_index(key))
    }

    pub fn try_index(&self, key: impl Into<Value>) -> Result<Value, String> {
        request("Java.index", &[&self.wire(), &key.into().wire()])
    }

    pub fn set_index(&self, key: impl Into<Value>, value: impl Into<Value>) -> Value {
        unwrap(self.try_set_index(key, value))
    }

    pub fn try_set_index(
        &self,
        key: impl Into<Value>,
        value: impl Into<Value>,
    ) -> Result<Value, String> {
        request(
            "Java.setIndex",
            &[&self.wire(), &key.into().wire(), &value.into().wire()],
        )
    }

    pub fn to_vec_of<T: FromValue>(&self) -> Vec<T> {
        unwrap(self.try_to_vec_of())
    }

    pub fn try_to_vec_of<T: FromValue>(&self) -> Result<Vec<T>, String> {
        match request("Java.toList", &[&self.wire()])? {
            Self::Null => Ok(Vec::new()),
            Self::String(lines) => {
                if lines.is_empty() {
                    return Ok(Vec::new());
                }
                lines
                    .split('\n')
                    .map(|hex| {
                        let bytes = decode_bytes(hex, "Java.toList")?;
                        let wire = String::from_utf8(bytes)
                            .map_err(|e| format!("Java.toList: invalid UTF-8: {e}"))?;
                        let value = Self::from_wire(&wire)?;
                        T::try_from_value(value)
                    })
                    .collect()
            }
            other => Err(format!("Java.toList: unexpected response {other:?}")),
        }
    }

    pub fn to_pairs_of<K: FromValue, V: FromValue>(&self) -> Vec<(K, V)> {
        unwrap(self.try_to_pairs_of())
    }

    pub fn try_to_pairs_of<K: FromValue, V: FromValue>(&self) -> Result<Vec<(K, V)>, String> {
        match request("Java.toMap", &[&self.wire()])? {
            Self::Null => Ok(Vec::new()),
            Self::String(lines) => {
                if lines.is_empty() {
                    return Ok(Vec::new());
                }
                lines
                    .split('\n')
                    .map(|line| {
                        let (k_hex, v_hex) = line
                            .split_once('\t')
                            .ok_or_else(|| "Java.toMap: malformed entry".to_owned())?;
                        let k_wire = String::from_utf8(decode_bytes(k_hex, "Java.toMap")?)
                            .map_err(|e| format!("Java.toMap: invalid UTF-8: {e}"))?;
                        let v_wire = String::from_utf8(decode_bytes(v_hex, "Java.toMap")?)
                            .map_err(|e| format!("Java.toMap: invalid UTF-8: {e}"))?;
                        let k = K::try_from_value(Self::from_wire(&k_wire)?)?;
                        let v = V::try_from_value(Self::from_wire(&v_wire)?)?;
                        Ok((k, v))
                    })
                    .collect()
            }
            other => Err(format!("Java.toMap: unexpected response {other:?}")),
        }
    }

    pub fn to_map_of<K: FromValue + Eq + Hash, V: FromValue>(&self) -> HashMap<K, V> {
        unwrap(self.try_to_map_of())
    }

    pub fn try_to_map_of<K: FromValue + Eq + Hash, V: FromValue>(
        &self,
    ) -> Result<HashMap<K, V>, String> {
        Ok(self.try_to_pairs_of::<K, V>()?.into_iter().collect())
    }

    pub fn to_bytes(&self) -> Option<Vec<u8>> {
        unwrap(self.try_to_bytes())
    }

    pub fn try_to_bytes(&self) -> Result<Option<Vec<u8>>, String> {
        if self.is_null() {
            return Ok(None);
        }
        match request("Java.toBytes", &[&self.wire()])? {
            Self::Null => Ok(None),
            Self::String(hex) => decode_bytes(&hex, "Java.toBytes").map(Some),
            other => Err(format!("Java.toBytes: unexpected response {other:?}")),
        }
    }

    pub fn call(&self, name: &str, args: impl IntoArgs) -> Value {
        unwrap(self.try_call(name, args))
    }

    pub fn try_call(&self, name: &str, args: impl IntoArgs) -> Result<Value, String> {
        self.try_call_exact(name, "*", args)
    }

    pub fn call_exact(&self, name: &str, signature: &str, args: impl IntoArgs) -> Value {
        unwrap(self.try_call_exact(name, signature, args))
    }

    pub fn try_call_exact(
        &self,
        name: &str,
        signature: &str,
        args: impl IntoArgs,
    ) -> Result<Value, String> {
        let values = args.to_values();
        invoke("Java.call", &[&self.wire(), name, signature], &values)
    }

    pub fn call_static(&self, name: &str, args: impl IntoArgs) -> Value {
        unwrap(self.try_call_static(name, args))
    }

    pub fn try_call_static(&self, name: &str, args: impl IntoArgs) -> Result<Value, String> {
        self.try_call_static_exact(name, "*", args)
    }

    pub fn call_static_exact(&self, name: &str, signature: &str, args: impl IntoArgs) -> Value {
        unwrap(self.try_call_static_exact(name, signature, args))
    }

    pub fn try_call_static_exact(
        &self,
        name: &str,
        signature: &str,
        args: impl IntoArgs,
    ) -> Result<Value, String> {
        let values = args.to_values();
        invoke("Java.static", &[&self.wire(), name, signature], &values)
    }

    pub fn new(&self, args: impl IntoArgs) -> Value {
        unwrap(self.try_new(args))
    }

    pub fn try_new(&self, args: impl IntoArgs) -> Result<Value, String> {
        self.try_new_exact("*", args)
    }

    pub fn new_exact(&self, signature: &str, args: impl IntoArgs) -> Value {
        unwrap(self.try_new_exact(signature, args))
    }

    pub fn try_new_exact(&self, signature: &str, args: impl IntoArgs) -> Result<Value, String> {
        let values = args.to_values();
        invoke("Java.new", &[&self.wire(), signature], &values)
    }

    pub fn get(&self, name: &str) -> Value {
        unwrap(self.try_get(name))
    }

    pub fn try_get(&self, name: &str) -> Result<Value, String> {
        request("Java.get", &[&self.wire(), name])
    }

    pub fn set(&self, name: &str, value: impl Into<Value>) -> Value {
        unwrap(self.try_set(name, value))
    }

    pub fn try_set(&self, name: &str, value: impl Into<Value>) -> Result<Value, String> {
        request("Java.set", &[&self.wire(), name, &value.into().wire()])
    }

    pub fn get_static(&self, name: &str) -> Value {
        unwrap(self.try_get_static(name))
    }

    pub fn try_get_static(&self, name: &str) -> Result<Value, String> {
        request("Java.getStatic", &[&self.wire(), name])
    }

    pub fn set_static(&self, name: &str, value: impl Into<Value>) -> Value {
        unwrap(self.try_set_static(name, value))
    }

    pub fn try_set_static(&self, name: &str, value: impl Into<Value>) -> Result<Value, String> {
        request(
            "Java.setStatic",
            &[&self.wire(), name, &value.into().wire()],
        )
    }

    pub fn length(&self) -> usize {
        unwrap(self.try_length())
    }

    pub fn try_length(&self) -> Result<usize, String> {
        match request("Java.length", &[&self.wire()])? {
            Self::Int(value) if value >= 0 => Ok(value as usize),
            _ => Err("Java.length: expected a nonnegative int".into()),
        }
    }

    pub fn at(&self, index: usize) -> Value {
        unwrap(self.try_at(index))
    }

    pub fn try_at(&self, index: usize) -> Result<Value, String> {
        request("Java.at", &[&self.wire(), &index.to_string()])
    }

    pub fn put(&self, index: usize, value: impl Into<Value>) -> Value {
        unwrap(self.try_put(index, value))
    }

    pub fn try_put(&self, index: usize, value: impl Into<Value>) -> Result<Value, String> {
        request(
            "Java.put",
            &[&self.wire(), &index.to_string(), &value.into().wire()],
        )
    }
}

impl fmt::Display for Value {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.to_java_string())
    }
}

impl PartialEq<&str> for Value {
    fn eq(&self, other: &&str) -> bool {
        self.as_str() == Some(*other)
    }
}

impl PartialEq<str> for Value {
    fn eq(&self, other: &str) -> bool {
        self.as_str() == Some(other)
    }
}

impl PartialEq<String> for Value {
    fn eq(&self, other: &String) -> bool {
        self.as_str() == Some(other.as_str())
    }
}

impl PartialEq<bool> for Value {
    fn eq(&self, other: &bool) -> bool {
        self.as_bool() == Some(*other)
    }
}

impl PartialEq<i32> for Value {
    fn eq(&self, other: &i32) -> bool {
        self.as_i32() == Some(*other)
    }
}

impl PartialEq<i64> for Value {
    fn eq(&self, other: &i64) -> bool {
        self.as_i64() == Some(*other)
    }
}

impl PartialEq<f64> for Value {
    fn eq(&self, other: &f64) -> bool {
        self.as_f64() == Some(*other)
    }
}

fn float_wire(value: f64) -> String {
    if value == f64::INFINITY {
        "Infinity".into()
    } else if value == f64::NEG_INFINITY {
        "-Infinity".into()
    } else {
        value.to_string()
    }
}

macro_rules! scalar_from {
    ($variant:ident, $target:ty, $($source:ty),+ $(,)?) => {
        $(impl From<$source> for Value {
            fn from(value: $source) -> Self {
                Self::$variant(<$target>::from(value))
            }
        })+
    };
}

scalar_from!(Bool, bool, bool);
scalar_from!(Int, i32, i8, u8, i16, u16, i32);
scalar_from!(Long, i64, u32, i64);
scalar_from!(Float, f32, f32);
scalar_from!(Double, f64, f64);
scalar_from!(String, String, String, &str, &String, char);

impl From<()> for Value {
    fn from(_: ()) -> Self {
        Self::Null
    }
}

impl From<&Value> for Value {
    fn from(value: &Value) -> Self {
        value.clone()
    }
}

impl From<&[u8]> for Value {
    fn from(bytes: &[u8]) -> Self {
        Java::bytes(bytes)
    }
}

impl From<Vec<u8>> for Value {
    fn from(bytes: Vec<u8>) -> Self {
        Java::bytes(&bytes)
    }
}

impl From<&Vec<u8>> for Value {
    fn from(bytes: &Vec<u8>) -> Self {
        Java::bytes(bytes)
    }
}

impl<T: Into<Value>> From<Option<T>> for Value {
    fn from(value: Option<T>) -> Self {
        value.map(Into::into).unwrap_or(Self::Null)
    }
}

#[allow(dead_code)]
fn _keep_encode_used() {
    let _ = encode;
}
