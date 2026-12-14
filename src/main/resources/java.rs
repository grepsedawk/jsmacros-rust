// SPDX-License-Identifier: MIT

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

fn request(method: &str, args: &[&str]) -> Result<Value, String> {
    let wire = crate::try_call(method, args)?
        .ok_or_else(|| format!("{method}: missing encoded result"))?;
    Value::from_wire(&wire).map_err(|error| format!("{method}: {error}"))
}

fn unwrap<T>(result: Result<T, String>) -> T {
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

    pub fn array(component: &str, args: &[Value]) -> Value {
        unwrap(Self::try_array(component, args))
    }

    pub fn try_array(component: &str, args: &[Value]) -> Result<Value, String> {
        invoke("Java.array", &[component], args)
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

    pub fn handle_id(&self) -> Option<u64> {
        match self {
            Self::Object(value) => Some(value.0 .0),
            _ => None,
        }
    }

    pub fn call(&self, name: &str, args: &[Value]) -> Value {
        unwrap(self.try_call(name, args))
    }

    pub fn try_call(&self, name: &str, args: &[Value]) -> Result<Value, String> {
        self.try_call_exact(name, "*", args)
    }

    pub fn call_exact(&self, name: &str, signature: &str, args: &[Value]) -> Value {
        unwrap(self.try_call_exact(name, signature, args))
    }

    pub fn try_call_exact(
        &self,
        name: &str,
        signature: &str,
        args: &[Value],
    ) -> Result<Value, String> {
        invoke("Java.call", &[&self.wire(), name, signature], args)
    }

    pub fn call_static(&self, name: &str, args: &[Value]) -> Value {
        unwrap(self.try_call_static(name, args))
    }

    pub fn try_call_static(&self, name: &str, args: &[Value]) -> Result<Value, String> {
        self.try_call_static_exact(name, "*", args)
    }

    pub fn call_static_exact(&self, name: &str, signature: &str, args: &[Value]) -> Value {
        unwrap(self.try_call_static_exact(name, signature, args))
    }

    pub fn try_call_static_exact(
        &self,
        name: &str,
        signature: &str,
        args: &[Value],
    ) -> Result<Value, String> {
        invoke("Java.static", &[&self.wire(), name, signature], args)
    }

    pub fn new(&self, args: &[Value]) -> Value {
        unwrap(self.try_new(args))
    }

    pub fn try_new(&self, args: &[Value]) -> Result<Value, String> {
        self.try_new_exact("*", args)
    }

    pub fn new_exact(&self, signature: &str, args: &[Value]) -> Value {
        unwrap(self.try_new_exact(signature, args))
    }

    pub fn try_new_exact(&self, signature: &str, args: &[Value]) -> Result<Value, String> {
        invoke("Java.new", &[&self.wire(), signature], args)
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

impl From<&Value> for Value {
    fn from(value: &Value) -> Self {
        value.clone()
    }
}

impl<T: Into<Value>> From<Option<T>> for Value {
    fn from(value: Option<T>) -> Self {
        value.map(Into::into).unwrap_or(Self::Null)
    }
}
