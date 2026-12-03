//! JNI 边界。薄薄一层：Java 传进来的 handle 换成 Engine，调用完原样返回。
//!
//! 协议本身在 `kingver-core`（固件也编同一份），这里只剩壳。
//!
//! handle 不是裸指针，而是注册表里的 id——原因很实际：
//! 服务停止时 Java 先停 BLE 再销毁引擎，但 BLE 回调可能有最后一两个还在路上。
//! 裸指针方案下这就是 use-after-free；用 id + Arc 查表，晚到的调用直接查不到，安全返回。

mod engine;

use engine::{Callbacks, Engine};
use jni::objects::{JByteArray, JClass, JIntArray, JLongArray, JObject, JObjectArray, JString};
use jni::sys::{jboolean, jint, jlong};
use jni::JNIEnv;
use std::collections::HashMap;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

static REGISTRY: OnceLock<Mutex<HashMap<i64, Arc<Engine>>>> = OnceLock::new();
static NEXT_ID: AtomicI64 = AtomicI64::new(1);

fn registry() -> &'static Mutex<HashMap<i64, Arc<Engine>>> {
    REGISTRY.get_or_init(|| Mutex::new(HashMap::new()))
}

fn register(e: Engine) -> jlong {
    let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
    match registry().lock() {
        Ok(mut m) => {
            m.insert(id, Arc::new(e));
            id
        }
        Err(_) => 0,
    }
}

fn lookup(handle: jlong) -> Option<Arc<Engine>> {
    if handle == 0 {
        return None;
    }
    let m = registry().lock().ok()?;
    m.get(&handle).cloned()
}

fn unregister(handle: jlong) {
    if let Ok(mut m) = registry().lock() {
        m.remove(&handle);
    }
}

fn bytes_of(env: &mut JNIEnv, arr: &JByteArray, len: jint) -> Vec<u8> {
    let mut v = match env.convert_byte_array(arr) {
        Ok(v) => v,
        Err(_) => return Vec::new(),
    };
    let n = (len.max(0) as usize).min(v.len());
    v.truncate(n);
    v.into_iter().map(|b| b as u8).collect()
}

#[no_mangle]
pub extern "system" fn Java_com_kingver_relay_NativeCore_nativeCreate<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    callback: JObject<'local>,
) -> jlong {
    let vm = match env.get_java_vm() {
        Ok(vm) => vm,
        Err(_) => return 0,
    };
    let obj = match env.new_global_ref(&callback) {
        Ok(g) => g,
        Err(_) => return 0,
    };
    register(Engine::new(Arc::new(Callbacks::new(vm, obj))))
}

#[no_mangle]
pub extern "system" fn Java_com_kingver_relay_NativeCore_nativeDestroy<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    unregister(handle);
}

#[no_mangle]
pub extern "system" fn Java_com_kingver_relay_NativeCore_nativeFeedBle<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    data: JByteArray<'local>,
    len: jint,
    mtu: jint,
    show: jboolean,
) {
    let Some(e) = lookup(handle) else {
        return;
    };
    let buf = bytes_of(&mut env, &data, len);
    if !buf.is_empty() {
        e.feed_ble(&buf, mtu, show != 0);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kingver_relay_NativeCore_nativeFeedCloud<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    data: JByteArray<'local>,
    len: jint,
    mtu: jint,
    show: jboolean,
) {
    let Some(e) = lookup(handle) else {
        return;
    };
    let buf = bytes_of(&mut env, &data, len);
    if !buf.is_empty() {
        e.feed_cloud(&buf, mtu, show != 0);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kingver_relay_NativeCore_nativeSnapshot<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> JIntArray<'local> {
    let empty = env.new_int_array(0).expect("alloc");
    let Some(e) = lookup(handle) else {
        return empty;
    };
    let flat = e.snapshot();
    match env.new_int_array(flat.len() as i32) {
        Ok(arr) => {
            if env.set_int_array_region(&arr, 0, &flat).is_err() {
                return empty;
            }
            arr
        }
        Err(_) => empty,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kingver_relay_NativeCore_nativeSnapshotFrames<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    mtu: jint,
) -> JObjectArray<'local> {
    let empty = env.new_object_array(0, "[B", JObject::null()).expect("alloc");
    let Some(e) = lookup(handle) else {
        return empty;
    };
    let frames = e.snapshot_frames(mtu);
    let arr = match env.new_object_array(frames.len() as i32, "[B", JObject::null()) {
        Ok(a) => a,
        Err(_) => return empty,
    };
    for (i, f) in frames.iter().enumerate() {
        let ba = match env.byte_array_from_slice(f) {
            Ok(b) => b,
            Err(_) => continue,
        };
        if env.set_object_array_element(&arr, i as i32, &ba).is_err() {
            let _ = env.exception_clear();
        }
    }
    arr
}

#[no_mangle]
pub extern "system" fn Java_com_kingver_relay_NativeCore_nativeStats<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> JLongArray<'local> {
    let empty = env.new_long_array(0).expect("alloc");
    let Some(e) = lookup(handle) else {
        return empty;
    };
    let s = e.stats();
    match env.new_long_array(4) {
        Ok(arr) => {
            if env.set_long_array_region(&arr, 0, &s).is_err() {
                return empty;
            }
            arr
        }
        Err(_) => empty,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kingver_relay_NativeCore_nativeClear<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    if let Some(e) = lookup(handle) {
        e.clear();
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kingver_relay_NativeCore_nativeResetLinks<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    if let Some(e) = lookup(handle) {
        e.reset_links();
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kingver_relay_NativeCore_nativeNotice<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    kind: jint,
    text: JString<'local>,
) {
    let Some(e) = lookup(handle) else {
        return;
    };
    let s: String = env.get_string(&text).map(|s| s.into()).unwrap_or_default();
    e.notice(kind, &s);
}

#[no_mangle]
pub extern "system" fn Java_com_kingver_relay_NativeCore_nativeResync<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    mtu: jint,
) -> jint {
    match lookup(handle) {
        Some(e) => e.resync(mtu) as jint,
        None => 0,
    }
}

/// 告诉引擎「当前画布已经交给对端了」，之后同一版本的 REQ_SYNC 不再重复推。
///
/// Java 侧走「从别的板拷画面」的快照路径时用：那条路不经过 `resync`，
/// 但设备紧接着会发 REQ_SYNC，不标记的话整份画布会被再推一遍。
#[no_mangle]
pub extern "system" fn Java_com_kingver_relay_NativeCore_nativeMarkSynced<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    if let Some(e) = lookup(handle) {
        e.mark_synced();
    }
}

/// 画布上有多少条笔画（0 = 空）。用来判断这台设备的引擎是不是已经有自己的画面。
#[no_mangle]
pub extern "system" fn Java_com_kingver_relay_NativeCore_nativeCanvasLen<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jint {
    match lookup(handle) {
        Some(e) => e.canvas_len() as jint,
        None => 0,
    }
}
