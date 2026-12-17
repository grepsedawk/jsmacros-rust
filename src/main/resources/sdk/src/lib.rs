// SPDX-License-Identifier: MIT

pub mod api;
mod callbacks;
pub mod java;
mod macros;

use callbacks::{release, try_call};
use std::collections::{BTreeMap, HashMap};
use std::fmt;
use std::hash::Hash;
use std::ops::Deref;
use std::sync::{Arc, Mutex, OnceLock};

pub use api::events;
pub use api::libraries::*;
pub use api::types;
pub use callbacks::{JsMacros, Listener};
pub use java::{IntoArgs, Java, JavaObject, Value};

pub(crate) fn encode(value: &str) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut encoded = String::with_capacity(value.len() * 2);
    for byte in value.bytes() {
        encoded.push(HEX[(byte >> 4) as usize] as char);
        encoded.push(HEX[(byte & 15) as usize] as char);
    }
    encoded
}

pub(crate) fn decode_bytes(value: &str, method: &str) -> Result<Vec<u8>, String> {
    fn digit(byte: u8) -> Option<u8> {
        match byte {
            b'0'..=b'9' => Some(byte - b'0'),
            b'a'..=b'f' => Some(byte - b'a' + 10),
            b'A'..=b'F' => Some(byte - b'A' + 10),
            _ => None,
        }
    }
    if value.len() % 2 != 0 {
        return Err(format!("JsMacros {method}: response has odd-length hex"));
    }
    value
        .as_bytes()
        .chunks_exact(2)
        .map(|pair| match (digit(pair[0]), digit(pair[1])) {
            (Some(high), Some(low)) => Ok(high * 16 + low),
            _ => Err(format!("JsMacros {method}: response contains invalid hex")),
        })
        .collect()
}

pub(crate) fn decode(value: &str, method: &str) -> String {
    let bytes = decode_bytes(value, method).unwrap_or_else(|e| panic!("{e}"));
    String::from_utf8(bytes)
        .unwrap_or_else(|error| panic!("JsMacros {method}: response is not UTF-8: {error}"))
}

pub(crate) fn call(method: &str, args: &[&str]) -> Option<String> {
    try_call(method, args).unwrap_or_else(|error| panic!("JsMacros {method}: {error}"))
}

pub(crate) fn required(method: &str, args: &[&str]) -> String {
    call(method, args).unwrap_or_else(|| panic!("JsMacros {method}: unexpected null response"))
}

pub(crate) fn void(method: &str, args: &[&str]) {
    if call(method, args).is_some() {
        panic!("JsMacros {method}: expected null response for void call");
    }
}

pub struct Event;

impl Event {
    pub fn name() -> String {
        std::env::var("JSMACROS_EVENT").unwrap_or_default()
    }

    pub fn raw() -> Value {
        Java::root("event")
    }

    pub fn get<E: TypedEvent>() -> E {
        E::current()
    }

    pub fn try_get<E: TypedEvent>() -> Result<E, String> {
        E::try_current()
    }
}

pub struct Root {
    name: &'static str,
    cached: OnceLock<Value>,
}

impl Root {
    pub const fn new(name: &'static str) -> Self {
        Self {
            name,
            cached: OnceLock::new(),
        }
    }

    pub fn get_root(&self) -> &Value {
        self.cached.get_or_init(|| Java::root(self.name))
    }
}

impl Deref for Root {
    type Target = Value;

    fn deref(&self) -> &Self::Target {
        self.get_root()
    }
}

impl From<&Root> for Value {
    fn from(root: &Root) -> Self {
        root.get_root().clone()
    }
}

impl From<Root> for Value {
    fn from(root: Root) -> Self {
        root.get_root().clone()
    }
}

#[allow(non_upper_case_globals)]
pub static event: Root = Root::new("event");
#[allow(non_upper_case_globals)]
pub static context: Root = Root::new("context");
#[allow(non_upper_case_globals)]
pub static file: Root = Root::new("file");

#[derive(Debug)]
pub struct Slot<T>(Arc<Mutex<Option<T>>>);

impl<T> Clone for Slot<T> {
    fn clone(&self) -> Self {
        Self(Arc::clone(&self.0))
    }
}

impl<T> Default for Slot<T> {
    fn default() -> Self {
        Self::new()
    }
}

impl<T> Slot<T> {
    pub fn new() -> Self {
        Self(Arc::new(Mutex::new(None)))
    }

    pub fn with(value: T) -> Self {
        Self(Arc::new(Mutex::new(Some(value))))
    }

    pub fn set(&self, value: T) {
        *self.0.lock().unwrap() = Some(value);
    }

    pub fn clear(&self) {
        *self.0.lock().unwrap() = None;
    }

    pub fn take(&self) -> Option<T> {
        self.0.lock().unwrap().take()
    }

    pub fn is_some(&self) -> bool {
        self.0.lock().unwrap().is_some()
    }

    pub fn get(&self) -> Option<T>
    where
        T: Clone,
    {
        self.0.lock().unwrap().clone()
    }
}

#[derive(Debug)]
pub struct Shared<T>(Arc<Mutex<T>>);

impl<T> Clone for Shared<T> {
    fn clone(&self) -> Self {
        Self(Arc::clone(&self.0))
    }
}

impl<T: Default> Default for Shared<T> {
    fn default() -> Self {
        Self::new(T::default())
    }
}

impl<T> Shared<T> {
    pub fn new(value: T) -> Self {
        Self(Arc::new(Mutex::new(value)))
    }

    pub fn set(&self, value: T) {
        *self.0.lock().unwrap() = value;
    }

    pub fn get(&self) -> T
    where
        T: Clone,
    {
        self.0.lock().unwrap().clone()
    }

    pub fn update<R>(&self, f: impl FnOnce(&mut T) -> R) -> R {
        f(&mut *self.0.lock().unwrap())
    }
}

#[derive(Clone, Debug)]
pub struct JavaWrapperBase(pub(crate) Value);

impl JavaWrapperBase {
    pub(crate) fn wrap(value: Value) -> Self {
        Self(value)
    }

    pub fn new(value: Value) -> Self {
        Self(value)
    }

    pub fn raw(&self) -> &Value {
        &self.0
    }

    pub fn into_raw(self) -> Value {
        self.0
    }

    pub fn call(&self, name: &str, args: impl IntoArgs) -> Value {
        self.0.call(name, args)
    }

    pub fn try_call(&self, name: &str, args: impl IntoArgs) -> Result<Value, String> {
        self.0.try_call(name, args)
    }

    pub fn get(&self, field: &str) -> Value {
        self.0.get(field)
    }

    pub fn try_get(&self, field: &str) -> Result<Value, String> {
        self.0.try_get(field)
    }

    pub fn set(&self, field: &str, value: impl Into<Value>) -> Value {
        self.0.set(field, value)
    }

    pub fn try_set(&self, field: &str, value: impl Into<Value>) -> Result<Value, String> {
        self.0.try_set(field, value)
    }

    pub fn is_instance(&self, class_name: &str) -> bool {
        self.0.is_instance(class_name)
    }
}

impl fmt::Display for JavaWrapperBase {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0.to_java_string())
    }
}

impl AsValue for JavaWrapperBase {
    fn as_value(&self) -> &Value {
        &self.0
    }
}

impl From<JavaWrapperBase> for Value {
    fn from(base: JavaWrapperBase) -> Self {
        base.0
    }
}

impl From<&JavaWrapperBase> for Value {
    fn from(base: &JavaWrapperBase) -> Self {
        base.0.clone()
    }
}

pub trait AsValue {
    fn as_value(&self) -> &Value;
}

impl AsValue for Value {
    fn as_value(&self) -> &Value {
        self
    }
}

impl AsValue for Root {
    fn as_value(&self) -> &Value {
        self.get_root()
    }
}

pub trait FromValue: Sized {
    fn try_from_value(value: Value) -> Result<Self, String>;

    fn from_value(value: Value, ctx: &str) -> Self {
        Self::try_from_value(value).unwrap_or_else(|e| panic!("JsMacros {ctx}: {e}"))
    }
}

impl FromValue for () {
    fn try_from_value(_value: Value) -> Result<Self, String> {
        Ok(())
    }
}

impl FromValue for Value {
    fn try_from_value(value: Value) -> Result<Self, String> {
        Ok(value)
    }
}

impl FromValue for bool {
    fn try_from_value(value: Value) -> Result<Self, String> {
        value
            .as_bool()
            .ok_or_else(|| format!("expected bool, got {value:?}"))
    }
}

impl FromValue for i32 {
    fn try_from_value(value: Value) -> Result<Self, String> {
        value
            .as_i32()
            .ok_or_else(|| format!("expected i32, got {value:?}"))
    }
}

impl FromValue for i64 {
    fn try_from_value(value: Value) -> Result<Self, String> {
        value
            .as_i64()
            .ok_or_else(|| format!("expected i64, got {value:?}"))
    }
}

impl FromValue for f64 {
    fn try_from_value(value: Value) -> Result<Self, String> {
        value
            .as_f64()
            .ok_or_else(|| format!("expected f64, got {value:?}"))
    }
}

impl FromValue for char {
    fn try_from_value(value: Value) -> Result<Self, String> {
        value
            .as_str()
            .and_then(|s| {
                let mut chars = s.chars();
                match (chars.next(), chars.next()) {
                    (Some(c), None) => Some(c),
                    _ => None,
                }
            })
            .ok_or_else(|| format!("expected char, got {value:?}"))
    }
}

impl FromValue for String {
    fn try_from_value(value: Value) -> Result<Self, String> {
        match value {
            Value::String(s) => Ok(s),
            Value::Object(_) if value.is_instance("java.lang.CharSequence") => {
                Ok(value.to_java_string())
            }
            other => Err(format!("expected String, got {other:?}")),
        }
    }
}

impl<T: FromValue> FromValue for Option<T> {
    fn try_from_value(value: Value) -> Result<Self, String> {
        match value {
            Value::Null => Ok(None),
            other => T::try_from_value(other).map(Some),
        }
    }
}

impl<T: FromValue> FromValue for Vec<T> {
    fn try_from_value(value: Value) -> Result<Self, String> {
        value.try_to_vec_of()
    }
}

impl<K: FromValue + Eq + Hash, V: FromValue> FromValue for HashMap<K, V> {
    fn try_from_value(value: Value) -> Result<Self, String> {
        value.try_to_map_of()
    }
}

pub trait IntoText {
    fn into_text_value(self) -> Value;
}

impl IntoText for &str {
    fn into_text_value(self) -> Value {
        Value::from(self)
    }
}

impl IntoText for String {
    fn into_text_value(self) -> Value {
        Value::from(self)
    }
}

impl IntoText for &String {
    fn into_text_value(self) -> Value {
        Value::from(self)
    }
}

impl IntoText for char {
    fn into_text_value(self) -> Value {
        Value::from(self)
    }
}

impl IntoText for types::TextHelper {
    fn into_text_value(self) -> Value {
        self.into()
    }
}

impl IntoText for &types::TextHelper {
    fn into_text_value(self) -> Value {
        self.into()
    }
}

impl IntoText for Value {
    fn into_text_value(self) -> Value {
        self
    }
}

impl IntoText for &Value {
    fn into_text_value(self) -> Value {
        self.clone()
    }
}

pub trait NullableArg<Target> {
    fn into_nullable_value(self) -> Value;
}

impl<Target> NullableArg<Target> for () {
    fn into_nullable_value(self) -> Value {
        Value::Null
    }
}

impl<Target> NullableArg<Target> for Value {
    fn into_nullable_value(self) -> Value {
        self
    }
}

impl<Target> NullableArg<Target> for &Value {
    fn into_nullable_value(self) -> Value {
        self.clone()
    }
}

impl<Target> NullableArg<Target> for &Root {
    fn into_nullable_value(self) -> Value {
        self.get_root().clone()
    }
}

impl NullableArg<String> for &str {
    fn into_nullable_value(self) -> Value {
        Value::from(self)
    }
}

impl NullableArg<String> for String {
    fn into_nullable_value(self) -> Value {
        Value::from(self)
    }
}

impl NullableArg<String> for &String {
    fn into_nullable_value(self) -> Value {
        Value::from(self)
    }
}

impl NullableArg<bool> for bool {
    fn into_nullable_value(self) -> Value {
        Value::Bool(self)
    }
}

impl NullableArg<i32> for i32 {
    fn into_nullable_value(self) -> Value {
        Value::Int(self)
    }
}

impl NullableArg<i64> for i64 {
    fn into_nullable_value(self) -> Value {
        Value::Long(self)
    }
}

impl NullableArg<f64> for f64 {
    fn into_nullable_value(self) -> Value {
        Value::Double(self)
    }
}

impl NullableArg<char> for char {
    fn into_nullable_value(self) -> Value {
        Value::from(self)
    }
}

impl NullableArg<Vec<u8>> for &[u8] {
    fn into_nullable_value(self) -> Value {
        Java::bytes(self)
    }
}

impl NullableArg<Vec<u8>> for Vec<u8> {
    fn into_nullable_value(self) -> Value {
        Java::bytes(&self)
    }
}

impl NullableArg<Vec<u8>> for &Vec<u8> {
    fn into_nullable_value(self) -> Value {
        Java::bytes(self)
    }
}

impl<const N: usize> NullableArg<Vec<u8>> for [u8; N] {
    fn into_nullable_value(self) -> Value {
        Java::bytes(&self)
    }
}

impl<const N: usize> NullableArg<Vec<u8>> for &[u8; N] {
    fn into_nullable_value(self) -> Value {
        Java::bytes(self)
    }
}

impl<Target, T: NullableArg<Target>> NullableArg<Target> for Option<T> {
    fn into_nullable_value(self) -> Value {
        self.map(NullableArg::into_nullable_value)
            .unwrap_or(Value::Null)
    }
}

pub trait ListItem<Target> {
    fn into_list_item(self) -> Value;
}

impl ListItem<String> for &str {
    fn into_list_item(self) -> Value {
        Value::from(self)
    }
}

impl ListItem<String> for String {
    fn into_list_item(self) -> Value {
        Value::from(self)
    }
}

impl ListItem<String> for &String {
    fn into_list_item(self) -> Value {
        Value::from(self)
    }
}

impl ListItem<bool> for bool {
    fn into_list_item(self) -> Value {
        Value::Bool(self)
    }
}

impl ListItem<bool> for &bool {
    fn into_list_item(self) -> Value {
        Value::Bool(*self)
    }
}

impl ListItem<i32> for i32 {
    fn into_list_item(self) -> Value {
        Value::Int(self)
    }
}

impl ListItem<i32> for &i32 {
    fn into_list_item(self) -> Value {
        Value::Int(*self)
    }
}

impl ListItem<i64> for i64 {
    fn into_list_item(self) -> Value {
        Value::Long(self)
    }
}

impl ListItem<i64> for &i64 {
    fn into_list_item(self) -> Value {
        Value::Long(*self)
    }
}

impl ListItem<f64> for f64 {
    fn into_list_item(self) -> Value {
        Value::Double(self)
    }
}

impl ListItem<f64> for &f64 {
    fn into_list_item(self) -> Value {
        Value::Double(*self)
    }
}

impl ListItem<char> for char {
    fn into_list_item(self) -> Value {
        Value::from(self)
    }
}

impl ListItem<char> for &char {
    fn into_list_item(self) -> Value {
        Value::from(*self)
    }
}

macro_rules! impl_value_items {
    ($($t:ty),+ $(,)?) => {
        $(
            impl ListItem<Value> for $t {
                fn into_list_item(self) -> Value {
                    Value::from(self)
                }
            }
            impl MapEntryItem<Value> for $t {
                fn into_map_item(self) -> Value {
                    Value::from(self)
                }
            }
        )+
    };
}

impl_value_items!(bool, i32, i64, f32, f64, char, &str, String, &String, Value, &Value, &Root);

#[derive(Clone, Copy)]
pub enum CollectionKind {
    List,
    Set,
    Array(&'static str),
}

fn build_collection(kind: CollectionKind, values: Vec<Value>) -> Value {
    match kind {
        CollectionKind::List => Java::list(values),
        CollectionKind::Set => Java::set_of(values),
        CollectionKind::Array(component) => Java::array(component, values),
    }
}

pub trait IntoJavaList<Target> {
    fn into_java_collection(self, kind: CollectionKind) -> Value;
}

impl<Target> IntoJavaList<Target> for () {
    fn into_java_collection(self, _kind: CollectionKind) -> Value {
        Value::Null
    }
}

impl<Target> IntoJavaList<Target> for Value {
    fn into_java_collection(self, _kind: CollectionKind) -> Value {
        self
    }
}

impl<Target> IntoJavaList<Target> for &Value {
    fn into_java_collection(self, _kind: CollectionKind) -> Value {
        self.clone()
    }
}

impl<Target, T: ListItem<Target>> IntoJavaList<Target> for Vec<T> {
    fn into_java_collection(self, kind: CollectionKind) -> Value {
        build_collection(
            kind,
            self.into_iter().map(ListItem::into_list_item).collect(),
        )
    }
}

impl<Target, T: ListItem<Target> + Clone> IntoJavaList<Target> for &Vec<T> {
    fn into_java_collection(self, kind: CollectionKind) -> Value {
        build_collection(
            kind,
            self.iter().cloned().map(ListItem::into_list_item).collect(),
        )
    }
}

impl<Target, T: ListItem<Target> + Clone> IntoJavaList<Target> for &[T] {
    fn into_java_collection(self, kind: CollectionKind) -> Value {
        build_collection(
            kind,
            self.iter().cloned().map(ListItem::into_list_item).collect(),
        )
    }
}

impl<Target, T: ListItem<Target>, const N: usize> IntoJavaList<Target> for [T; N] {
    fn into_java_collection(self, kind: CollectionKind) -> Value {
        build_collection(
            kind,
            self.into_iter().map(ListItem::into_list_item).collect(),
        )
    }
}

impl<Target, T: ListItem<Target> + Clone, const N: usize> IntoJavaList<Target> for &[T; N] {
    fn into_java_collection(self, kind: CollectionKind) -> Value {
        build_collection(
            kind,
            self.iter().cloned().map(ListItem::into_list_item).collect(),
        )
    }
}

impl<Target, L: IntoJavaList<Target>> IntoJavaList<Target> for Option<L> {
    fn into_java_collection(self, kind: CollectionKind) -> Value {
        self.map(|list| list.into_java_collection(kind))
            .unwrap_or(Value::Null)
    }
}

pub trait MapEntryItem<Target> {
    fn into_map_item(self) -> Value;
}

impl MapEntryItem<String> for &str {
    fn into_map_item(self) -> Value {
        Value::from(self)
    }
}

impl MapEntryItem<String> for String {
    fn into_map_item(self) -> Value {
        Value::from(self)
    }
}

impl MapEntryItem<String> for &String {
    fn into_map_item(self) -> Value {
        Value::from(self)
    }
}

impl MapEntryItem<bool> for bool {
    fn into_map_item(self) -> Value {
        Value::Bool(self)
    }
}

impl MapEntryItem<i32> for i32 {
    fn into_map_item(self) -> Value {
        Value::Int(self)
    }
}

impl MapEntryItem<i64> for i64 {
    fn into_map_item(self) -> Value {
        Value::Long(self)
    }
}

impl MapEntryItem<f64> for f64 {
    fn into_map_item(self) -> Value {
        Value::Double(self)
    }
}

impl MapEntryItem<char> for char {
    fn into_map_item(self) -> Value {
        Value::from(self)
    }
}

pub trait IntoJavaMap<KT, VT> {
    fn into_java_map(self) -> Value;
}

impl<KT, VT> IntoJavaMap<KT, VT> for () {
    fn into_java_map(self) -> Value {
        Value::Null
    }
}

impl<KT, VT> IntoJavaMap<KT, VT> for Value {
    fn into_java_map(self) -> Value {
        self
    }
}

impl<KT, VT> IntoJavaMap<KT, VT> for &Value {
    fn into_java_map(self) -> Value {
        self.clone()
    }
}

impl<KT, VT, K: MapEntryItem<KT>, V: MapEntryItem<VT>> IntoJavaMap<KT, VT> for HashMap<K, V> {
    fn into_java_map(self) -> Value {
        Java::map(
            self.into_iter()
                .map(|(k, v)| (k.into_map_item(), v.into_map_item())),
        )
    }
}

impl<KT, VT, K: MapEntryItem<KT> + Clone, V: MapEntryItem<VT> + Clone> IntoJavaMap<KT, VT>
    for &HashMap<K, V>
{
    fn into_java_map(self) -> Value {
        Java::map(
            self.iter()
                .map(|(k, v)| (k.clone().into_map_item(), v.clone().into_map_item())),
        )
    }
}

impl<KT, VT, K: MapEntryItem<KT>, V: MapEntryItem<VT>> IntoJavaMap<KT, VT> for BTreeMap<K, V> {
    fn into_java_map(self) -> Value {
        Java::map(
            self.into_iter()
                .map(|(k, v)| (k.into_map_item(), v.into_map_item())),
        )
    }
}

impl<KT, VT, K: MapEntryItem<KT> + Clone, V: MapEntryItem<VT> + Clone> IntoJavaMap<KT, VT>
    for &BTreeMap<K, V>
{
    fn into_java_map(self) -> Value {
        Java::map(
            self.iter()
                .map(|(k, v)| (k.clone().into_map_item(), v.clone().into_map_item())),
        )
    }
}

impl<KT, VT, K: MapEntryItem<KT>, V: MapEntryItem<VT>> IntoJavaMap<KT, VT> for Vec<(K, V)> {
    fn into_java_map(self) -> Value {
        Java::map(
            self.into_iter()
                .map(|(k, v)| (k.into_map_item(), v.into_map_item())),
        )
    }
}

impl<KT, VT, K: MapEntryItem<KT> + Clone, V: MapEntryItem<VT> + Clone> IntoJavaMap<KT, VT>
    for &[(K, V)]
{
    fn into_java_map(self) -> Value {
        Java::map(
            self.iter()
                .map(|(k, v)| (k.clone().into_map_item(), v.clone().into_map_item())),
        )
    }
}

impl<KT, VT, K: MapEntryItem<KT>, V: MapEntryItem<VT>, const N: usize> IntoJavaMap<KT, VT>
    for [(K, V); N]
{
    fn into_java_map(self) -> Value {
        Java::map(
            self.into_iter()
                .map(|(k, v)| (k.into_map_item(), v.into_map_item())),
        )
    }
}

impl<KT, VT, K: MapEntryItem<KT> + Clone, V: MapEntryItem<VT> + Clone, const N: usize>
    IntoJavaMap<KT, VT> for &[(K, V); N]
{
    fn into_java_map(self) -> Value {
        Java::map(
            self.iter()
                .map(|(k, v)| (k.clone().into_map_item(), v.clone().into_map_item())),
        )
    }
}

impl<KT, VT, M: IntoJavaMap<KT, VT>> IntoJavaMap<KT, VT> for Option<M> {
    fn into_java_map(self) -> Value {
        self.map(IntoJavaMap::into_java_map).unwrap_or(Value::Null)
    }
}

pub trait VarArgItem<Target> {
    fn into_vararg_value(self) -> Value;
}

impl VarArgItem<String> for &str {
    fn into_vararg_value(self) -> Value {
        Value::from(self)
    }
}

impl VarArgItem<String> for String {
    fn into_vararg_value(self) -> Value {
        Value::from(self)
    }
}

impl VarArgItem<String> for &String {
    fn into_vararg_value(self) -> Value {
        Value::from(self)
    }
}

impl VarArgItem<bool> for bool {
    fn into_vararg_value(self) -> Value {
        Value::Bool(self)
    }
}

impl VarArgItem<i32> for i32 {
    fn into_vararg_value(self) -> Value {
        Value::Int(self)
    }
}

impl VarArgItem<i64> for i64 {
    fn into_vararg_value(self) -> Value {
        Value::Long(self)
    }
}

impl VarArgItem<f64> for f64 {
    fn into_vararg_value(self) -> Value {
        Value::Double(self)
    }
}

impl VarArgItem<char> for char {
    fn into_vararg_value(self) -> Value {
        Value::from(self)
    }
}

macro_rules! impl_vararg_value_scalars {
    ($($t:ty),+ $(,)?) => {
        $(impl VarArgItem<Value> for $t {
            fn into_vararg_value(self) -> Value {
                Value::from(self)
            }
        })+
    };
}

impl_vararg_value_scalars!(
    bool, i32, i64, f32, f64, char, &str, String, &String, Value, &Value, &Root
);

pub trait IntoVarArgs<Target> {
    fn into_varargs_vec(self) -> Vec<Value>;
}

impl<Target> IntoVarArgs<Target> for () {
    fn into_varargs_vec(self) -> Vec<Value> {
        Vec::new()
    }
}

impl<Target, A: VarArgItem<Target> + Clone> IntoVarArgs<Target> for &[A] {
    fn into_varargs_vec(self) -> Vec<Value> {
        self.iter()
            .cloned()
            .map(VarArgItem::into_vararg_value)
            .collect()
    }
}

impl<Target, A: VarArgItem<Target> + Clone, const N: usize> IntoVarArgs<Target> for &[A; N] {
    fn into_varargs_vec(self) -> Vec<Value> {
        self.iter()
            .cloned()
            .map(VarArgItem::into_vararg_value)
            .collect()
    }
}

impl<Target, A: VarArgItem<Target>, const N: usize> IntoVarArgs<Target> for [A; N] {
    fn into_varargs_vec(self) -> Vec<Value> {
        self.into_iter().map(VarArgItem::into_vararg_value).collect()
    }
}

impl<Target, A: VarArgItem<Target>> IntoVarArgs<Target> for Vec<A> {
    fn into_varargs_vec(self) -> Vec<Value> {
        self.into_iter().map(VarArgItem::into_vararg_value).collect()
    }
}

macro_rules! tuple_into_varargs {
    ($($name:ident : $idx:tt),+ $(,)?) => {
        impl<Target, $($name: VarArgItem<Target>),+> IntoVarArgs<Target> for ($($name,)+) {
            fn into_varargs_vec(self) -> Vec<Value> {
                vec![$(self.$idx.into_vararg_value()),+]
            }
        }
    };
}

tuple_into_varargs!(A: 0);
tuple_into_varargs!(A: 0, B: 1);
tuple_into_varargs!(A: 0, B: 1, C: 2);
tuple_into_varargs!(A: 0, B: 1, C: 2, D: 3);
tuple_into_varargs!(A: 0, B: 1, C: 2, D: 3, E: 4);
tuple_into_varargs!(A: 0, B: 1, C: 2, D: 3, E: 4, F: 5);
tuple_into_varargs!(A: 0, B: 1, C: 2, D: 3, E: 4, F: 5, G: 6);
tuple_into_varargs!(A: 0, B: 1, C: 2, D: 3, E: 4, F: 5, G: 6, H: 7);

macro_rules! scalar_into_varargs {
    ($($t:ty),+ $(,)?) => {
        $(impl<Target> IntoVarArgs<Target> for $t
        where
            $t: VarArgItem<Target>,
        {
            fn into_varargs_vec(self) -> Vec<Value> {
                vec![self.into_vararg_value()]
            }
        })+
    };
}

macro_rules! ref_into_varargs {
    ($($t:ty),+ $(,)?) => {
        $(impl<'a, Target> IntoVarArgs<Target> for &'a $t
        where
            &'a $t: VarArgItem<Target>,
        {
            fn into_varargs_vec(self) -> Vec<Value> {
                vec![self.into_vararg_value()]
            }
        })+
    };
}

scalar_into_varargs!(bool, i32, i64, f32, f64, char, String, Value);
ref_into_varargs!(str, String, Value, Root);

pub trait TypedEvent: FromValue + AsValue + Into<Value> {
    const NAME: &'static str;
    const JAVA_CLASS: &'static str;
    const CANCELLABLE: bool;

    fn try_current() -> Result<Self, String> {
        Self::try_from_value(Java::root("event"))
    }

    fn current() -> Self {
        Self::try_current()
            .unwrap_or_else(|e| panic!("JsMacros expected event {}: {e}", Self::NAME))
    }
}

#[doc(hidden)]
#[macro_export]
macro_rules! define_java_wrapper {
    ($name:ident, $parent:ty, $java_class:literal) => {
        #[derive(Clone, Debug)]
        pub struct $name(pub(crate) $parent);

        impl $name {
            pub const JAVA_CLASS: &'static str = $java_class;

            pub(crate) fn wrap(value: $crate::Value) -> Self {
                Self(<$parent>::wrap(value))
            }
        }

        impl std::ops::Deref for $name {
            type Target = $parent;

            fn deref(&self) -> &Self::Target {
                &self.0
            }
        }

        impl std::fmt::Display for $name {
            fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
                f.write_str(&$crate::AsValue::as_value(self).to_java_string())
            }
        }

        impl $crate::AsValue for $name {
            fn as_value(&self) -> &$crate::Value {
                $crate::AsValue::as_value(&self.0)
            }
        }

        impl From<$name> for $crate::Value {
            fn from(wrapper: $name) -> Self {
                wrapper.0.into()
            }
        }

        impl From<&$name> for $crate::Value {
            fn from(wrapper: &$name) -> Self {
                $crate::AsValue::as_value(wrapper).clone()
            }
        }

        impl From<&$name> for $name {
            fn from(wrapper: &$name) -> Self {
                wrapper.clone()
            }
        }

        impl From<$crate::Value> for $name {
            fn from(value: $crate::Value) -> Self {
                <$name as $crate::FromValue>::from_value(value, stringify!($name))
            }
        }

        impl From<&$crate::Value> for $name {
            fn from(value: &$crate::Value) -> Self {
                <$name as $crate::FromValue>::from_value(value.clone(), stringify!($name))
            }
        }

        impl From<&$crate::Root> for $name {
            fn from(root: &$crate::Root) -> Self {
                <$name as $crate::FromValue>::from_value(
                    root.get_root().clone(),
                    stringify!($name),
                )
            }
        }

        impl $crate::FromValue for $name {
            fn try_from_value(value: $crate::Value) -> Result<Self, String> {
                if value.is_instance($java_class) {
                    Ok(Self::wrap(value))
                } else {
                    Err(format!("expected {}, got {value:?}", $java_class))
                }
            }
        }

        impl<T> $crate::ListItem<T> for $name
        where
            $name: Into<T>,
        {
            fn into_list_item(self) -> $crate::Value {
                $crate::Value::from(self)
            }
        }

        impl<T> $crate::ListItem<T> for &$name
        where
            for<'a> &'a $name: Into<T>,
        {
            fn into_list_item(self) -> $crate::Value {
                $crate::Value::from(self)
            }
        }

        impl<T> $crate::MapEntryItem<T> for $name
        where
            $name: Into<T>,
        {
            fn into_map_item(self) -> $crate::Value {
                $crate::Value::from(self)
            }
        }

        impl<T> $crate::MapEntryItem<T> for &$name
        where
            for<'a> &'a $name: Into<T>,
        {
            fn into_map_item(self) -> $crate::Value {
                $crate::Value::from(self)
            }
        }

        impl<T> $crate::NullableArg<T> for $name
        where
            $name: Into<T>,
        {
            fn into_nullable_value(self) -> $crate::Value {
                $crate::Value::from(self)
            }
        }

        impl<T> $crate::NullableArg<T> for &$name
        where
            for<'a> &'a $name: Into<T>,
        {
            fn into_nullable_value(self) -> $crate::Value {
                $crate::Value::from(self)
            }
        }

        impl<T> $crate::VarArgItem<T> for $name
        where
            $name: Into<T>,
        {
            fn into_vararg_value(self) -> $crate::Value {
                $crate::Value::from(self)
            }
        }

        impl<T> $crate::VarArgItem<T> for &$name
        where
            for<'a> &'a $name: Into<T>,
        {
            fn into_vararg_value(self) -> $crate::Value {
                $crate::Value::from(self)
            }
        }

        impl<T> $crate::IntoVarArgs<T> for $name
        where
            $name: $crate::VarArgItem<T>,
        {
            fn into_varargs_vec(self) -> Vec<$crate::Value> {
                vec![$crate::VarArgItem::into_vararg_value(self)]
            }
        }

        impl<T> $crate::IntoVarArgs<T> for &$name
        where
            for<'a> &'a $name: $crate::VarArgItem<T>,
        {
            fn into_varargs_vec(self) -> Vec<$crate::Value> {
                vec![$crate::VarArgItem::into_vararg_value(self)]
            }
        }
    };
}

pub mod prelude {
    pub use crate::api::events;
    pub use crate::api::libraries::*;
    pub use crate::api::types::Pos3D;
    pub use crate::callbacks::{JsMacros, Listener};
    pub use crate::java::{Java, Value};
    pub use crate::{context, event, file, jlist, jmap, java, try_java};
    pub use crate::{AsValue, Event, Shared, Slot, TypedEvent};
    pub type LocalPlayer = crate::api::types::ClientPlayerEntityHelper;
}
