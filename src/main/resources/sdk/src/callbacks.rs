// SPDX-License-Identifier: MIT
use crate::{decode, encode, java::Value, AsValue, FromValue, TypedEvent};
use std::cell::Cell;
use std::collections::HashMap;
use std::io::{self, Write};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{mpsc, Arc, Condvar, LazyLock, Mutex, Once};

thread_local! { static CHANNEL: Cell<i64> = const { Cell::new(0) }; }
static MAIN: Mutex<()> = Mutex::new(());
static START: Once = Once::new();
static REPLIES: LazyLock<Mutex<HashMap<i64, mpsc::Sender<String>>>> =
    LazyLock::new(Default::default);
static RELEASES: Mutex<Vec<u64>> = Mutex::new(Vec::new());
static NEXT: AtomicU64 = AtomicU64::new(1);
type Handler = Arc<dyn Fn(Vec<Value>) -> Value + Send + Sync>;
#[derive(Default)]
struct Registry {
    handlers: HashMap<u64, (Handler, bool)>,
    running: usize,
    closed: bool,
}
static REGISTRY: LazyLock<Mutex<Registry>> = LazyLock::new(Default::default);
static CHANGED: Condvar = Condvar::new();

pub(crate) fn release(id: u64) {
    RELEASES.lock().unwrap().push(id);
}

fn read_replies() {
    for line in io::stdin().lines().map_while(Result::ok) {
        let Some((channel, body)) = line.split_once(':') else {
            break;
        };
        let Ok(channel) = channel.parse::<i64>() else {
            break;
        };
        if let Some(invocation) = body.strip_prefix("invoke\t") {
            let mut fields = invocation.split('\t');
            let Some(id) = fields.next().and_then(|v| v.parse::<u64>().ok()) else {
                break;
            };
            let args: Vec<_> = fields.map(|v| decode(v, "callback")).collect();
            let listener = {
                let mut state = REGISTRY.lock().unwrap();
                state.running += 1;
                state.handlers.get(&id).cloned()
            };
            std::thread::spawn(move || {
                CHANNEL.set(channel);
                let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                    let values = args.iter().map(|v| Value::from_wire(v).unwrap()).collect();
                    match &listener {
                        Some((handler, _)) => handler(values),
                        None => panic!("Rust callback {id} is no longer registered"),
                    }
                }));
                let failed = result.is_err();
                match result {
                    Ok(value) => {
                        let _ = try_call("return", &[&value.wire()]);
                    }
                    Err(error) => {
                        let reason = error
                            .downcast_ref::<String>()
                            .map(String::as_str)
                            .or_else(|| error.downcast_ref::<&str>().copied())
                            .unwrap_or("Rust callback panicked");
                        let _ = try_call("panic", &[reason]);
                    }
                }
                let mut state = REGISTRY.lock().unwrap();
                if failed || matches!(listener, Some((_, true))) {
                    state.handlers.remove(&id);
                }
                state.running -= 1;
                CHANGED.notify_all();
            });
        } else if let Some(sender) = REPLIES.lock().unwrap().remove(&channel) {
            let _ = sender.send(body.to_owned());
        }
    }
    REGISTRY.lock().unwrap().closed = true;
    REPLIES.lock().unwrap().clear();
    CHANGED.notify_all();
}

fn exchange(channel: i64, method: &str, args: &[&str]) -> Result<Option<String>, String> {
    let prefix = std::env::var("JSMACROS_RPC").map_err(|e| e.to_string())?;
    let mut request = format!("{prefix}{channel}:{method}");
    for arg in args {
        request.push('\t');
        request.push_str(&encode(arg));
    }
    let (sender, receiver) = mpsc::channel();
    REPLIES.lock().unwrap().insert(channel, sender);
    if REGISTRY.lock().unwrap().closed {
        return Err("Rust bridge closed".into());
    }
    {
        let mut stdout = io::stdout().lock();
        writeln!(stdout, "{request}")
            .and_then(|_| stdout.flush())
            .map_err(|e| e.to_string())?;
    }
    let response = receiver.recv().map_err(|e| e.to_string())?;
    if response == "null" {
        Ok(None)
    } else if let Some(v) = response.strip_prefix("ok\t") {
        Ok(Some(decode(v, method)))
    } else if let Some(e) = response.strip_prefix("error\t") {
        Err(decode(e, method))
    } else {
        Err(format!("invalid reply {response:?}"))
    }
}

pub(crate) fn try_call(method: &str, args: &[&str]) -> Result<Option<String>, String> {
    START.call_once(|| {
        std::thread::spawn(read_replies);
    });
    let mut channel = CHANNEL.get();
    let _guard = if channel == 0 {
        match MAIN.try_lock() {
            Ok(guard) => Some(guard),
            Err(_) => {
                channel = -(NEXT.fetch_add(1, Ordering::Relaxed) as i64);
                None
            }
        }
    } else {
        None
    };
    let dropped = std::mem::take(&mut *RELEASES.lock().unwrap());
    if !dropped.is_empty() {
        let ids: Vec<_> = dropped.iter().map(u64::to_string).collect();
        exchange(
            channel,
            "Java.release",
            &ids.iter().map(String::as_str).collect::<Vec<_>>(),
        )?;
    }
    exchange(channel, method, args)
}

#[derive(Clone, Copy, Debug)]
pub struct Listener(u64);
impl Listener {
    pub fn off(self) {
        crate::void("Callback.off", &[&self.0.to_string()]);
        REGISTRY.lock().unwrap().handlers.remove(&self.0);
        CHANGED.notify_all();
    }
}

struct ListenerGuard(Option<Listener>, Option<Listener>);
impl Drop for ListenerGuard {
    fn drop(&mut self) {
        if let Some(listener) = self.0.take() {
            listener.off();
        }
        if let Some(listener) = self.1.take() {
            listener.off();
        }
    }
}

pub struct JsMacros;
impl JsMacros {
    fn register(once: bool, handler: Handler) -> Listener {
        let id = NEXT.fetch_add(1, Ordering::Relaxed);
        REGISTRY
            .lock()
            .unwrap()
            .handlers
            .insert(id, (handler, once));
        Listener(id)
    }

    fn listen(
        event: &str,
        joined: bool,
        once: bool,
        filterer: Option<&Value>,
        handler: impl Fn(Value, crate::types::EventContainer) + Send + Sync + 'static,
    ) -> Listener {
        let listener = Self::register(
            once,
            Arc::new(move |mut args| {
                let raw_context = args.pop().unwrap();
                let raw_event = args.pop().unwrap();
                let context = crate::types::EventContainer::from_value(
                    raw_context,
                    "JsMacros callback context",
                );
                handler(raw_event, context);
                Value::Null
            }),
        );
        let method = if once { "Callback.once" } else { "Callback.on" };
        let id = listener.0.to_string();
        let joined_str = joined.to_string();
        let result = match filterer {
            Some(filter) => {
                let filter_wire = filter.wire();
                try_call(method, &[&id, event, &joined_str, &filter_wire])
            }
            None => try_call(method, &[&id, event, &joined_str]),
        };
        if let Err(error) = result {
            REGISTRY.lock().unwrap().handlers.remove(&listener.0);
            panic!("{method}: {error}");
        }
        listener
    }

    pub fn on(
        event: &str,
        handler: impl Fn(Value, crate::types::EventContainer) + Send + Sync + 'static,
    ) -> Listener {
        Self::listen(event, false, false, None, handler)
    }

    pub fn once(
        event: &str,
        handler: impl Fn(Value, crate::types::EventContainer) + Send + Sync + 'static,
    ) -> Listener {
        Self::listen(event, false, true, None, handler)
    }

    pub fn on_joined(
        event: &str,
        handler: impl Fn(Value, crate::types::EventContainer) + Send + Sync + 'static,
    ) -> Listener {
        Self::listen(event, true, false, None, handler)
    }

    pub fn once_joined(
        event: &str,
        handler: impl Fn(Value, crate::types::EventContainer) + Send + Sync + 'static,
    ) -> Listener {
        Self::listen(event, true, true, None, handler)
    }

    pub fn on_event<E: TypedEvent>(
        handler: impl Fn(E, crate::types::EventContainer) + Send + Sync + 'static,
    ) -> Listener {
        Self::listen(E::NAME, false, false, None, move |raw, ctx| {
            handler(E::from_value(raw, E::NAME), ctx);
        })
    }

    pub fn once_event<E: TypedEvent>(
        handler: impl Fn(E, crate::types::EventContainer) + Send + Sync + 'static,
    ) -> Listener {
        Self::listen(E::NAME, false, true, None, move |raw, ctx| {
            handler(E::from_value(raw, E::NAME), ctx);
        })
    }

    pub fn on_event_joined<E: TypedEvent>(
        handler: impl Fn(E, crate::types::EventContainer) + Send + Sync + 'static,
    ) -> Listener {
        Self::listen(E::NAME, true, false, None, move |raw, ctx| {
            handler(E::from_value(raw, E::NAME), ctx);
        })
    }

    pub fn once_event_joined<E: TypedEvent>(
        handler: impl Fn(E, crate::types::EventContainer) + Send + Sync + 'static,
    ) -> Listener {
        Self::listen(E::NAME, true, true, None, move |raw, ctx| {
            handler(E::from_value(raw, E::NAME), ctx);
        })
    }

    pub fn on_filtered<E: TypedEvent>(
        filter: impl Into<crate::types::EventFilterer>,
        joined: bool,
        handler: impl Fn(E, crate::types::EventContainer) + Send + Sync + 'static,
    ) -> Listener {
        let filter: crate::types::EventFilterer = filter.into();
        Self::listen(
            E::NAME,
            joined,
            false,
            Some(filter.as_value()),
            move |raw, ctx| {
                handler(E::from_value(raw, E::NAME), ctx);
            },
        )
    }

    pub fn wait_for<E: TypedEvent>() -> (E, crate::types::EventContainer) {
        Self::wait_for_impl::<E>(false)
    }

    pub fn wait_for_joined<E: TypedEvent>() -> (E, crate::types::EventContainer) {
        Self::wait_for_impl::<E>(true)
    }

    fn wait_for_impl<E: TypedEvent>(joined: bool) -> (E, crate::types::EventContainer) {
        let result = crate::Java::root("JsMacros").call_exact(
            "waitForEvent",
            "java.lang.String,boolean",
            &[E::NAME.into(), joined.into()],
        );
        let ev = E::from_value(result.get("event"), "JsMacros::wait_for");
        let ctx = crate::types::EventContainer::from_value(
            result.get("context"),
            "JsMacros::wait_for",
        );
        (ev, ctx)
    }

    pub fn wait_for_matching<E: TypedEvent>(
        filter: impl Fn(E) -> bool + Send + Sync + 'static,
        run_before: impl Fn() + Send + Sync + 'static,
    ) -> (E, crate::types::EventContainer) {
        Self::wait_for_matching_impl(false, filter, run_before)
    }

    pub fn wait_for_matching_joined<E: TypedEvent>(
        filter: impl Fn(E) -> bool + Send + Sync + 'static,
        run_before: impl Fn() + Send + Sync + 'static,
    ) -> (E, crate::types::EventContainer) {
        Self::wait_for_matching_impl(true, filter, run_before)
    }

    fn wait_for_matching_impl<E: TypedEvent>(
        joined: bool,
        filter: impl Fn(E) -> bool + Send + Sync + 'static,
        run_before: impl Fn() + Send + Sync + 'static,
    ) -> (E, crate::types::EventContainer) {
        let (filter_cb, filter_listener) = Self::wrap(move |mut args| {
            let raw = args.drain(..).next().unwrap_or(Value::Null);
            Value::Bool(filter(E::from_value(raw, "JsMacros::wait_for_matching")))
        });
        let (before_cb, before_listener) = Self::wrap(move |_| {
            run_before();
            Value::Null
        });
        let _guard = ListenerGuard(Some(filter_listener), Some(before_listener));
        let result = crate::Java::root("JsMacros").call_exact(
            "waitForEvent",
            "java.lang.String,boolean,xyz.wagyourtail.jsmacros.core.MethodWrapper,xyz.wagyourtail.jsmacros.core.MethodWrapper",
            &[E::NAME.into(), joined.into(), filter_cb, before_cb],
        );
        let ev = E::from_value(result.get("event"), "JsMacros::wait_for_matching");
        let ctx = crate::types::EventContainer::from_value(
            result.get("context"),
            "JsMacros::wait_for_matching",
        );
        (ev, ctx)
    }

    pub fn off(listener: Listener) {
        listener.off();
    }

    pub fn wrap(
        handler: impl Fn(Vec<Value>) -> Value + Send + Sync + 'static,
    ) -> (Value, Listener) {
        let listener = Self::register(false, Arc::new(handler));
        let wrapper = crate::required("Callback.wrap", &[&listener.0.to_string()]);
        (Value::from_wire(&wrapper).unwrap(), listener)
    }

    pub fn callback(handler: impl Fn(Vec<Value>) -> Value + Send + Sync + 'static) -> Value {
        Self::wrap(handler).0
    }

    pub fn run() {
        assert_eq!(
            CHANNEL.get(),
            0,
            "cannot wait for callbacks inside a callback"
        );
        let mut state = REGISTRY.lock().unwrap();
        while !state.closed && (!state.handlers.is_empty() || state.running > 0) {
            state = CHANGED.wait(state).unwrap();
        }
    }
}
