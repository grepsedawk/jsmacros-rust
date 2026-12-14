// SPDX-License-Identifier: MIT
use crate::{decode, encode, java::Value};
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
        handler: impl Fn(Value, Value) + Send + Sync + 'static,
    ) -> Listener {
        let listener = Self::register(
            once,
            Arc::new(move |mut args| {
                let context = args.pop().unwrap();
                handler(args.pop().unwrap(), context);
                Value::Null
            }),
        );
        let method = if once { "Callback.once" } else { "Callback.on" };
        if let Err(error) = try_call(
            method,
            &[&listener.0.to_string(), event, &joined.to_string()],
        ) {
            REGISTRY.lock().unwrap().handlers.remove(&listener.0);
            panic!("{method}: {error}");
        }
        listener
    }
    pub fn on(event: &str, handler: impl Fn(Value, Value) + Send + Sync + 'static) -> Listener {
        Self::listen(event, false, false, handler)
    }
    pub fn once(event: &str, handler: impl Fn(Value, Value) + Send + Sync + 'static) -> Listener {
        Self::listen(event, false, true, handler)
    }
    pub fn on_joined(
        event: &str,
        handler: impl Fn(Value, Value) + Send + Sync + 'static,
    ) -> Listener {
        Self::listen(event, true, false, handler)
    }
    pub fn once_joined(
        event: &str,
        handler: impl Fn(Value, Value) + Send + Sync + 'static,
    ) -> Listener {
        Self::listen(event, true, true, handler)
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
