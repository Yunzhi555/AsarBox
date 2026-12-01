/*
 * AsarBox 存档引导脚本。
 *
 * 由本地服务注入到游戏 HTML 的 <head> 之后，在游戏自己的脚本之前执行：
 *   1. 同步拉取 /__asarbox/save/state.json，把导入的存档写进 localStorage；
 *   2. 处理 RPG Maker MV 的 .rpgsave（写入 RPG FileN 并合成读档列表 RPG Global）；
 *   3. 异步把 IndexedDB 数据灌回去（RPG Maker MZ / Unity 等）；
 *   4. 每 15 秒、页面隐藏或关闭时把当前 Web 存储回传给本地服务做私有快照。
 *
 * 用 localStorage 里的 seedId 做标记，同一份存档只灌一次，避免覆盖玩家后续进度。
 */
(function () {
  'use strict';

  var MARK = '__asarbox_seed';
  var STATE_URL = '/__asarbox/save/state.json';
  var SNAP_URL = '/__asarbox/save/snapshot';
  var MZ_DB = 'localforage';
  var MZ_STORE = 'keyvaluepairs';
  var MZ_PREFIX = 'rmmzsave.';
  var pageLoaded = false;
  var mzReloadKey = '__asarbox_mz_reload';

  // ------------------------------------------------------------ 灌档

  function pad2(n) {
    return n < 10 ? '0' + n : '' + n;
  }

  function formatPlaytime(sec) {
    sec = Math.floor(Number(sec) || 0);
    if (sec < 0) sec = 0;
    return Math.floor(sec / 3600) + ':' + pad2(Math.floor(sec % 3600 / 60)) + ':' + pad2(sec % 60);
  }

  function applyRpg(slots) {
    if (!slots || !slots.length || typeof LZString === 'undefined') return;
    var info = {};
    try {
      var existing = localStorage.getItem('RPG Global');
      if (existing) info = JSON.parse(LZString.decompressFromBase64(existing)) || {};
    } catch (e) {
      info = {};
    }
    for (var i = 0; i < slots.length; i++) {
      var slot = slots[i] || {};
      var id = parseInt(slot.slot, 10) || 1;
      var data = slot.data;
      try {
        if (!data && slot.json) data = LZString.compressToBase64(slot.json);
        if (!data) continue;
        localStorage.setItem('RPG File' + id, data);
        var plain = LZString.decompressFromBase64(data) || slot.json || '';
        var save = JSON.parse(plain);
        var system = (save && save.system) || {};
        info[id] = {
          title: system.gameTitle || '',
          characters: [],
          faces: [],
          playtime: formatPlaytime(system.playtime),
          timestamp: Date.now()
        };
      } catch (e) {
        // 单个槽解析失败不影响其他槽
      }
    }
    try {
      localStorage.setItem('RPG Global', LZString.compressToBase64(JSON.stringify(info)));
      console.log('[AsarBox] 已写入 RPG Maker 存档槽');
    } catch (e) {
    }
  }

  // ------------------------------------------------------------ RPG Maker MZ（localforage）

  /** .rmmzsave 内容：LZString(JsonEx) 的 base64；json 字段则为未压缩文本。 */
  function mzJson(entry) {
    if (!entry) return null;
    var text = entry.json || null;
    if (!text && entry.data) {
      try {
        if (typeof LZString !== 'undefined') text = LZString.decompressFromBase64(entry.data);
      } catch (e) {
        text = null;
      }
    }
    if (!text) return null;
    try {
      // 加密或损坏的存档解出来不是 JSON，直接忽略，避免写坏 localforage
      JSON.parse(text);
      return text;
    } catch (e) {
      return null;
    }
  }

  /** 打开 localforage 的数据库，缺少 object store 时升版本补建。 */
  function openMzDb(cb, version) {
    var request;
    try {
      request = version ? indexedDB.open(MZ_DB, version) : indexedDB.open(MZ_DB);
    } catch (e) {
      cb(null);
      return;
    }
    request.onupgradeneeded = function () {
      try {
        var db = request.result;
        if (!db.objectStoreNames.contains(MZ_STORE)) db.createObjectStore(MZ_STORE);
      } catch (e) {
      }
    };
    request.onblocked = function () {
      cb(null);
    };
    request.onerror = function () {
      cb(null);
    };
    request.onsuccess = function () {
      var db = request.result;
      if (!db.objectStoreNames.contains(MZ_STORE)) {
        var next = db.version + 1;
        try {
          db.close();
        } catch (e) {
        }
        if (version) {
          cb(null);
          return;
        }
        openMzDb(cb, next);
        return;
      }
      cb(db);
    };
  }

  /**
   * 把 MZ 存档写进 localforage：键名 rmmzsave.fileN / rmmzsave.global。
   * 没有 global.rmmzsave 时用各槽的 system.gameTitle / playtime 合成读档列表。
   */
  function applyMz(slots, global, done) {
    var finished = false;
    function finish() {
      if (finished) return;
      finished = true;
      if (done) done();
    }

    var decoded = [];
    var list = slots || [];
    for (var i = 0; i < list.length; i++) {
      var slot = list[i] || {};
      var json = mzJson(slot);
      if (json) decoded.push({ slot: parseInt(slot.slot, 10) || 1, json: json });
    }
    var globalJson = mzJson(global);
    if (!decoded.length && !globalJson) {
      finish();
      return;
    }
    if (!window.indexedDB) {
      finish();
      return;
    }

    openMzDb(function (db) {
      if (!db) {
        finish();
        return;
      }
      try {
        var tx = db.transaction(MZ_STORE, 'readwrite');
        var store = tx.objectStore(MZ_STORE);
        var closed = false;
        function close() {
          if (closed) return;
          closed = true;
          try {
            db.close();
          } catch (e) {
          }
          finish();
        }
        tx.oncomplete = close;
        tx.onerror = close;
        tx.onabort = close;

        var request = store.get(MZ_PREFIX + 'global');
        request.onerror = function () {
          close();
        };
        request.onsuccess = function () {
          var info = null;
          if (globalJson) {
            try {
              info = JSON.parse(globalJson);
            } catch (e) {
              info = null;
            }
          }
          if (!info) {
            try {
              info = JSON.parse(request.result);
            } catch (e) {
              info = null;
            }
          }
          if (!info || typeof info !== 'object') info = {};

          for (var i = 0; i < decoded.length; i++) {
            var item = decoded[i];
            try {
              store.put(item.json, MZ_PREFIX + 'file' + item.slot);
            } catch (e) {
              continue;
            }
            try {
              var save = JSON.parse(item.json);
              var system = (save && save.system) || {};
              info[item.slot] = {
                title: system.gameTitle || '',
                characters: [],
                faces: [],
                playtime: formatPlaytime(system.playtime),
                timestamp: Date.now()
              };
            } catch (e) {
              // 单个槽解析失败不影响其他槽
            }
          }
          try {
            store.put(JSON.stringify(info), MZ_PREFIX + 'global');
          } catch (e) {
          }
        };
      } catch (e) {
        try {
          db.close();
        } catch (e2) {
        }
        finish();
      }
    });
  }

  /** 存档灌入晚于页面 load 时，重载一次让游戏读到新存档。 */
  function reloadIfSeededLate(seedId) {
    if (!pageLoaded) return;
    try {
      if (sessionStorage.getItem(mzReloadKey) === seedId) return;
      sessionStorage.setItem(mzReloadKey, seedId);
    } catch (e) {
      return;
    }
    console.log('[AsarBox] MZ 存档晚于页面加载，重载一次');
    try {
      location.reload();
    } catch (e) {
    }
  }

  function seed() {
    var xhr;
    try {
      xhr = new XMLHttpRequest();
      xhr.open('GET', STATE_URL, false);
      xhr.send(null);
    } catch (e) {
      return;
    }
    if (xhr.status !== 200) return;

    var state;
    try {
      state = JSON.parse(xhr.responseText);
    } catch (e) {
      return;
    }
    if (!state || !state.seedId) return;
    try {
      if (localStorage.getItem(MARK) === state.seedId) return;
    } catch (e) {
      return;
    }

    var ls = state.localStorage || {};
    for (var k in ls) {
      if (!Object.prototype.hasOwnProperty.call(ls, k)) continue;
      try {
        localStorage.setItem(k, ls[k]);
      } catch (e) {
      }
    }
    applyRpg(state.rpgSlots);

    var done = function () {
      try {
        localStorage.setItem(MARK, state.seedId);
      } catch (e) {
      }
      console.log('[AsarBox] 存档已导入（' + state.seedId.substring(0, 8) + '）');
      if ((state.mzSlots && state.mzSlots.length) || state.mzGlobal) {
        reloadIfSeededLate(state.seedId);
      }
    };
    var afterIdb = function () {
      if ((state.mzSlots && state.mzSlots.length) || state.mzGlobal) {
        applyMz(state.mzSlots, state.mzGlobal, done);
      } else {
        done();
      }
    };
    if (state.indexedDB) {
      seedIdb(state.indexedDB, afterIdb);
    } else {
      afterIdb();
    }
  }

  // ------------------------------------------------------------ IndexedDB 灌回

  function decodeValue(v) {
    if (v && v.__asarbox === 'skip') return undefined;
    if (v && v.__asarbox === 'bytes' && typeof v.base64 === 'string') {
      try {
        var bin = atob(v.base64);
        var bytes = new Uint8Array(bin.length);
        for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
        return bytes.buffer;
      } catch (e) {
        return undefined;
      }
    }
    return v;
  }

  function seedIdb(dump, done) {
    var finished = false;
    function finish() {
      if (finished) return;
      finished = true;
      if (done) done();
    }
    try {
      if (!window.indexedDB || !dump || !dump.databases || !dump.databases.length) {
        finish();
        return;
      }
    } catch (e) {
      finish();
      return;
    }

    var list = dump.databases.slice();
    var index = 0;

    function next() {
      if (index >= list.length) {
        finish();
        return;
      }
      var spec = list[index++] || {};
      if (!spec.name) {
        next();
        return;
      }
      var request;
      try {
        request = indexedDB.deleteDatabase(spec.name);
      } catch (e) {
        openAndFill(spec, next);
        return;
      }
      request.onsuccess = request.onerror = request.onblocked = function () {
        openAndFill(spec, next);
      };
    }

    function openAndFill(spec, cb, bumpVersion) {
      var request;
      try {
        request = bumpVersion ? indexedDB.open(spec.name, bumpVersion)
          : indexedDB.open(spec.name);
      } catch (e) {
        cb();
        return;
      }
      request.onupgradeneeded = function () {
        var db = request.result;
        var stores = spec.stores || [];
        for (var i = 0; i < stores.length; i++) {
          var st = stores[i] || {};
          if (!st.name || db.objectStoreNames.contains(st.name)) continue;
          try {
            var options = {};
            if (st.keyPath !== undefined && st.keyPath !== null) options.keyPath = st.keyPath;
            if (st.autoIncrement) options.autoIncrement = true;
            db.createObjectStore(st.name, options);
          } catch (e) {
          }
        }
      };
      request.onerror = function () {
        cb();
      };
      request.onsuccess = function () {
        var db = request.result;
        try {
          // 页面脚本可能抢先建了一个空库，缺表时升版本补建一次
          var wanted = spec.stores || [];
          var missing = false;
          for (var w = 0; w < wanted.length; w++) {
            var want = wanted[w] || {};
            if (want.name && !db.objectStoreNames.contains(want.name)) {
              missing = true;
              break;
            }
          }
          if (missing) {
            var nextVersion = db.version + 1;
            db.close();
            if (bumpVersion) {
              cb();
            } else {
              openAndFill(spec, cb, nextVersion);
            }
            return;
          }
          var names = Array.prototype.slice.call(db.objectStoreNames);
          if (!names.length) {
            db.close();
            cb();
            return;
          }
          var tx = db.transaction(names, 'readwrite');
          var stores = spec.stores || [];
          for (var i = 0; i < stores.length; i++) {
            var st = stores[i] || {};
            if (!st.name || !db.objectStoreNames.contains(st.name)) continue;
            var os = tx.objectStore(st.name);
            var keys = st.keys || [];
            var values = st.values || [];
            for (var j = 0; j < keys.length; j++) {
              try {
                var value = decodeValue(values[j]);
                if (value === undefined) continue;
                os.put(value, keys[j]);
              } catch (e) {
              }
            }
          }
          var closed = false;
          function close() {
            if (closed) return;
            closed = true;
            try {
              db.close();
            } catch (e) {
            }
            cb();
          }
          tx.oncomplete = close;
          tx.onerror = close;
          tx.onabort = close;
        } catch (e) {
          try {
            db.close();
          } catch (e2) {
          }
          cb();
        }
      };
    }

    next();
  }

  // ------------------------------------------------------------ 快照回传

  var lastLocal = '';
  var lastFull = '';
  var lastFullAt = 0;

  function bodySig(body) {
    // 只保留长度和 32 位校验值，避免把整份快照字符串长期留在 JS 堆里
    var h = 5381;
    for (var i = 0; i < body.length; i++) {
      h = ((h << 5) + h + body.charCodeAt(i)) | 0;
    }
    return body.length + ':' + h;
  }

  function collectLocal() {
    var state = {
      format: 'asarbox-state',
      version: 1,
      localStorage: {}
    };
    try {
      for (var i = 0; i < localStorage.length; i++) {
        var key = localStorage.key(i);
        if (!key || key === MARK) continue;
        state.localStorage[key] = localStorage.getItem(key);
      }
    } catch (e) {
    }
    return state;
  }

  function encodeValue(value) {
    if (value === null || typeof value === 'string' || typeof value === 'number'
      || typeof value === 'boolean') {
      return value;
    }
    try {
      if (typeof Blob !== 'undefined' && value instanceof Blob) {
        return { __asarbox: 'skip' };
      }
    } catch (e) {
    }
    try {
      var text = JSON.stringify(value);
      if (text !== undefined) return JSON.parse(text);
    } catch (e) {
    }
    try {
      var bytes = null;
      if (value instanceof ArrayBuffer) {
        bytes = new Uint8Array(value);
      } else if (value && value.buffer instanceof ArrayBuffer) {
        bytes = new Uint8Array(value.buffer, value.byteOffset || 0,
          value.byteLength || value.buffer.byteLength);
      }
      if (bytes) {
        var bin = '';
        for (var i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
        return { __asarbox: 'bytes', base64: btoa(bin) };
      }
    } catch (e) {
    }
    try {
      return String(value);
    } catch (e) {
      return null;
    }
  }

  function dumpIdb(done) {
    var finished = false;
    function finish(result) {
      if (finished) return;
      finished = true;
      done(result);
    }
    try {
      if (!window.indexedDB) {
        finish(null);
        return;
      }
      if (!indexedDB.databases) {
        finish(null);
        return;
      }
    } catch (e) {
      finish(null);
      return;
    }

    indexedDB.databases().then(function (infos) {
      var out = { version: 1, databases: [] };
      if (!infos || !infos.length) {
        finish(out);
        return;
      }
      var pending = infos.length;

      infos.forEach(function (info) {
        if (!info || !info.name) {
          if (--pending === 0) finish(out);
          return;
        }
        var request;
        try {
          request = indexedDB.open(info.name);
        } catch (e) {
          if (--pending === 0) finish(out);
          return;
        }
        request.onupgradeneeded = function () {
        };
        request.onerror = function () {
          if (--pending === 0) finish(out);
        };
        request.onsuccess = function () {
          var db = request.result;
          var names = Array.prototype.slice.call(db.objectStoreNames);
          var entry = { name: info.name, version: db.version, stores: [] };
          var left = names.length;

          function closeEntry() {
            try {
              db.close();
            } catch (e) {
            }
            out.databases.push(entry);
            if (--pending === 0) finish(out);
          }

          if (!left) {
            closeEntry();
            return;
          }

          names.forEach(function (storeName) {
            var storeEntry = {
              name: storeName,
              keyPath: null,
              autoIncrement: false,
              keys: [],
              values: []
            };
            var settled = false;
            function settle() {
              if (settled) return;
              settled = true;
              if (--left === 0) closeEntry();
            }
            try {
              var tx = db.transaction(storeName, 'readonly');
              var os = tx.objectStore(storeName);
              storeEntry.keyPath = os.keyPath;
              storeEntry.autoIncrement = !!os.autoIncrement;
              var keysReq = os.getAllKeys();
              var valuesReq = os.getAll();
              var got = 0;
              function step() {
                if (settled) return;
                if (++got < 2) return;
                settled = true;
                storeEntry.keys = keysReq.result || [];
                storeEntry.values = (valuesReq.result || []).map(encodeValue);
                entry.stores.push(storeEntry);
                if (--left === 0) closeEntry();
              }
              keysReq.onsuccess = step;
              valuesReq.onsuccess = step;
              keysReq.onerror = valuesReq.onerror = settle;
            } catch (e) {
              settle();
            }
          });
        };
      });
    }).catch(function () {
      finish(null);
    });
  }

  function post(body) {
    try {
      if (navigator.sendBeacon && navigator.sendBeacon(SNAP_URL, body)) return;
    } catch (e) {
    }
    try {
      var xhr = new XMLHttpRequest();
      xhr.open('POST', SNAP_URL, true);
      xhr.setRequestHeader('Content-Type', 'application/json');
      xhr.send(body);
    } catch (e) {
    }
  }

  function send(withIdb, force) {
    if (!withIdb) {
      // 后台时不再每 15 秒序列化一次 localStorage，回到前台后继续
      if (document.hidden) return;
      var localState = collectLocal();
      var body = JSON.stringify(localState);
      var sig = bodySig(body);
      if (sig === lastLocal) return;
      lastLocal = sig;
      post(body);
      return;
    }
    var now = Date.now();
    // 频繁切后台时避免短时间内反复导出整个 IndexedDB
    if (!force && now - lastFullAt < 5000) return;
    lastFullAt = now;
    var state = collectLocal();
    dumpIdb(function (dump) {
      if (dump) state.indexedDB = dump;
      var fullBody = JSON.stringify(state);
      var sig = bodySig(fullBody);
      if (sig === lastFull) return;
      lastFull = sig;
      post(fullBody);
    });
  }

  // ------------------------------------------------------------ 启动

  try {
    window.addEventListener('load', function () {
      pageLoaded = true;
    });
  } catch (e) {
  }
  seed();

  try {
    setInterval(function () {
      send(false);
    }, 15000);
    window.addEventListener('pagehide', function () {
      send(true);
    });
    // 导出存档前由原生侧触发，先做一次包含 IndexedDB 的完整快照
    window.addEventListener('asarbox-snapshot', function () {
      send(true, true);
    });
    document.addEventListener('visibilitychange', function () {
      if (document.visibilityState === 'hidden') send(true);
    });
  } catch (e) {
  }
})();
