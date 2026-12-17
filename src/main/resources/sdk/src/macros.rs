// SPDX-License-Identifier: MIT

#[macro_export]
macro_rules! java {
    ($cls:literal :: $method:ident ( $($arg:expr),* $(,)? ) $($rest:tt)*) => {
        $crate::java!(@chain $crate::Java::class($cls).call_static(stringify!($method), &[$($crate::Value::from($arg)),*]) ; $($rest)*)
    };
    ($cls:literal :: $field:ident = $val:expr) => {
        $crate::Java::class($cls).set_static(stringify!($field), $val)
    };
    ($cls:literal :: $field:ident $($rest:tt)*) => {
        $crate::java!(@chain $crate::Java::class($cls).get_static(stringify!($field)) ; $($rest)*)
    };
    (new ( $cls:expr $(, $arg:expr)* $(,)? ) $($rest:tt)*) => {
        $crate::java!(@chain $crate::Java::class($cls).new(&[$($crate::Value::from($arg)),*]) ; $($rest)*)
    };
    (root ( $name:expr ) $($rest:tt)*) => {
        $crate::java!(@chain $crate::Java::root($name) ; $($rest)*)
    };
    (class ( $name:expr ) $($rest:tt)*) => {
        $crate::java!(@chain $crate::Java::class($name) ; $($rest)*)
    };
    (( $head:expr ) $($rest:tt)*) => {
        $crate::java!(@chain $crate::Value::from(&$head) ; $($rest)*)
    };
    ($head:ident $($rest:tt)*) => {
        $crate::java!(@chain $crate::Value::from(&$head) ; $($rest)*)
    };

    (@chain $acc:expr ; ) => { $acc };

    (@chain $acc:expr ; . $method:ident ( $($arg:expr),* $(,)? ) $($rest:tt)*) => {
        $crate::java!(@chain $acc.call(stringify!($method), &[$($crate::Value::from($arg)),*]) ; $($rest)*)
    };

    (@chain $acc:expr ; . $field:ident = $val:expr) => {
        $acc.set(stringify!($field), $val)
    };

    (@chain $acc:expr ; . $field:ident $($rest:tt)*) => {
        $crate::java!(@chain $acc.get(stringify!($field)) ; $($rest)*)
    };

    (@chain $acc:expr ; [ $idx:expr ] = $val:expr) => {
        $acc.set_index($idx, $val)
    };

    (@chain $acc:expr ; [ $idx:expr ] $($rest:tt)*) => {
        $crate::java!(@chain $acc.index($idx) ; $($rest)*)
    };
}

#[macro_export]
macro_rules! try_java {
    ($cls:literal :: $method:ident ( $($arg:expr),* $(,)? ) $($rest:tt)*) => {
        $crate::try_java!(@chain $crate::Java::try_class($cls).and_then(|c| c.try_call_static(stringify!($method), &[$($crate::Value::from($arg)),*])) ; $($rest)*)
    };
    ($cls:literal :: $field:ident = $val:expr) => {
        $crate::Java::try_class($cls).and_then(|c| c.try_set_static(stringify!($field), $val))
    };
    ($cls:literal :: $field:ident $($rest:tt)*) => {
        $crate::try_java!(@chain $crate::Java::try_class($cls).and_then(|c| c.try_get_static(stringify!($field))) ; $($rest)*)
    };
    (new ( $cls:expr $(, $arg:expr)* $(,)? ) $($rest:tt)*) => {
        $crate::try_java!(@chain $crate::Java::try_class($cls).and_then(|c| c.try_new(&[$($crate::Value::from($arg)),*])) ; $($rest)*)
    };
    (root ( $name:expr ) $($rest:tt)*) => {
        $crate::try_java!(@chain $crate::Java::try_root($name) ; $($rest)*)
    };
    (class ( $name:expr ) $($rest:tt)*) => {
        $crate::try_java!(@chain $crate::Java::try_class($name) ; $($rest)*)
    };
    (( $head:expr ) $($rest:tt)*) => {
        $crate::try_java!(@chain Ok::<$crate::Value, String>($crate::Value::from(&$head)) ; $($rest)*)
    };
    ($head:ident $($rest:tt)*) => {
        $crate::try_java!(@chain Ok::<$crate::Value, String>($crate::Value::from(&$head)) ; $($rest)*)
    };

    (@chain $acc:expr ; ) => { $acc };

    (@chain $acc:expr ; . $method:ident ( $($arg:expr),* $(,)? ) $($rest:tt)*) => {
        $crate::try_java!(@chain $acc.and_then(|v| v.try_call(stringify!($method), &[$($crate::Value::from($arg)),*])) ; $($rest)*)
    };

    (@chain $acc:expr ; . $field:ident = $val:expr) => {
        $acc.and_then(|v| v.try_set(stringify!($field), $val))
    };

    (@chain $acc:expr ; . $field:ident $($rest:tt)*) => {
        $crate::try_java!(@chain $acc.and_then(|v| v.try_get(stringify!($field))) ; $($rest)*)
    };

    (@chain $acc:expr ; [ $idx:expr ] = $val:expr) => {
        $acc.and_then(|v| v.try_set_index($idx, $val))
    };

    (@chain $acc:expr ; [ $idx:expr ] $($rest:tt)*) => {
        $crate::try_java!(@chain $acc.and_then(|v| v.try_index($idx)) ; $($rest)*)
    };
}

#[macro_export]
macro_rules! jlist {
    () => {
        $crate::Java::list(())
    };
    ($($elem:expr),+ $(,)?) => {
        $crate::Java::list(&[$($crate::Value::from($elem)),+])
    };
}

#[macro_export]
macro_rules! jmap {
    () => {
        $crate::Java::map(std::iter::empty::<($crate::Value, $crate::Value)>())
    };
    ($($key:expr => $val:expr),+ $(,)?) => {
        $crate::Java::map([$(($crate::Value::from($key), $crate::Value::from($val))),+])
    };
}
