/*
 * AsarBox 注入式汉化脚本。
 *
 * 由本地服务注入到游戏 HTML 的 <head> 之后，在游戏脚本之前执行：
 *   1. 覆盖 CanvasRenderingContext2D 的 fillText / strokeText / measureText；
 *   2. 用 MutationObserver 翻译 DOM 文本节点（WebGal 等 DOM 引擎）；
 *   3. 挂钩 RPG Maker MV/MZ 的 convertEscapeCharacters / addCommand / Bitmap.drawText，
 *      覆盖 Canvas 引擎里按转义码拆分的对话与菜单；
 *   4. 词典来自 MTool 格式，开关关闭时脚本直接返回，不改动任何内容，刷新即可还原原文。
 */
(function () {
  'use strict';

  var CONFIG = window.__asarboxI18n;
  var DICT = window.__asarboxDict;
  if (!CONFIG || !DICT || CONFIG.enabled !== true) return;

  function has(obj, key) {
    return Object.prototype.hasOwnProperty.call(obj, key);
  }

  /**
   * 英文/日文统一归一化：NFKC（全角半角、假名组合）、大小写、
   * 弯引号与连字符、换行处断词、连续空白。
   */
  function normalize(text) {
    if (typeof text !== 'string') return '';
    var s = text;
    try {
      if (String.prototype.normalize) s = s.normalize('NFKC');
    } catch (e) {
    }
    s = s.replace(/[\u2018\u2019\u02bc]/g, "'")
      .replace(/[\u201c\u201d]/g, '"')
      .replace(/-\s*\r?\n\s*/g, '')
      .replace(/\s+/g, ' ')
      .trim();
    return s.toLowerCase();
  }

  function hasCJK(s) {
    return /[\u3040-\u30ff\u3400-\u9fff\uf900-\ufaff]/.test(s);
  }

  // 归一化索引：处理英文大小写/空白差异，以及日文全角半角差异
  var NORM = {};
  var NORM_NOSPACE = {};
  (function buildIndex() {
    for (var key in DICT) {
      if (!has(DICT, key)) continue;
      var value = DICT[key];
      if (typeof value !== 'string') continue;
      var n = normalize(key);
      if (!n) continue;
      if (!has(NORM, n)) NORM[n] = value;
      if (hasCJK(n)) {
        var ns = n.replace(/\s+/g, '');
        if (ns && !has(NORM_NOSPACE, ns)) NORM_NOSPACE[ns] = value;
      }
    }
  })();

  function lookup(text) {
    if (typeof text !== 'string' || !text) return null;
    if (has(DICT, text)) return DICT[text];
    var n = normalize(text);
    if (!n) return null;
    if (has(NORM, n)) return NORM[n];
    if (hasCJK(n)) {
      var ns = n.replace(/\s+/g, '');
      if (ns && has(NORM_NOSPACE, ns)) return NORM_NOSPACE[ns];
      if (ns && has(NORM, ns)) return NORM[ns];
    }
    return null;
  }

  // RPG Maker 转义码：\C[1] \N[2] \FS[20] 以及 \{ \. 等
  var ESCAPE = '\\\\[A-Za-z]+\\[\\d+\\]|\\\\[{}.\|!<>\\\\$]';
  var LEAD = new RegExp('^(?:\\s|' + ESCAPE + ')*');
  var TRAIL = new RegExp('(?:\\s|' + ESCAPE + ')*$');

  var cache = typeof Map === 'function' ? new Map() : null;
  var CACHE_MAX = 1024;

  function translate(text) {
    if (typeof text !== 'string' || text.length === 0) return text;
    // 画布每帧会重复绘制同一批文本，小缓存能显著减少归一化开销
    if (cache && text.length <= 256) {
      var cached = cache.get(text);
      if (cached !== undefined) return cached;
    }
    var result = translateUncached(text);
    if (cache && text.length <= 256) {
      if (cache.size >= CACHE_MAX) cache.clear();
      cache.set(text, result);
    }
    return result;
  }

  function translateUncached(text) {
    var hit = lookup(text);
    if (hit !== null) return hit;

    // 首尾的空白和转义码原样保留，只翻译中间正文
    var lead = text.match(LEAD);
    var trail = text.match(TRAIL);
    lead = lead ? lead[0] : '';
    trail = trail ? trail[0] : '';
    if (lead.length + trail.length >= text.length) return text;
    var core = text.substring(lead.length, text.length - trail.length);
    if (!core) return text;
    hit = lookup(core);
    if (hit !== null) return lead + hit + trail;
    return text;
  }

  // ------------------------------------------------------------ Canvas

  var proto = window.CanvasRenderingContext2D
    ? window.CanvasRenderingContext2D.prototype : null;
  if (proto) {
    var fillText = proto.fillText;
    if (fillText) {
      proto.fillText = function (text, x, y, maxWidth) {
        text = translate(text);
        if (arguments.length >= 4) return fillText.call(this, text, x, y, maxWidth);
        return fillText.call(this, text, x, y);
      };
    }
    var strokeText = proto.strokeText;
    if (strokeText) {
      proto.strokeText = function (text, x, y, maxWidth) {
        text = translate(text);
        if (arguments.length >= 4) return strokeText.call(this, text, x, y, maxWidth);
        return strokeText.call(this, text, x, y);
      };
    }
    var measureText = proto.measureText;
    if (measureText) {
      proto.measureText = function (text) {
        return measureText.call(this, translate(text));
      };
    }
  }

  // ------------------------------------------------------------ DOM

  var SKIP_TAGS = {
    SCRIPT: 1, STYLE: 1, NOSCRIPT: 1, TEXTAREA: 1, CODE: 1, PRE: 1,
    SVG: 1, MATH: 1, RT: 1, RP: 1
  };
  var originals = typeof WeakMap === 'function' ? new WeakMap() : null;
  var lastWritten = typeof WeakMap === 'function' ? new WeakMap() : null;
  var queue = [];
  var queueHead = 0;
  var scheduled = false;

  function processText(node) {
    if (!node || !node.parentNode) return;
    var tag = node.parentNode.tagName;
    if (tag && SKIP_TAGS[tag]) return;
    var current = node.nodeValue;
    if (!current) return;
    if (lastWritten && lastWritten.get(node) === current) return;
    if (originals && !originals.has(node)) originals.set(node, current);
    var translated = translate(current);
    if (translated === current) return;
    if (lastWritten) lastWritten.set(node, translated);
    node.nodeValue = translated;
  }

  function walk(root) {
    if (!root || root.nodeType !== 1) return;
    if (root.tagName && SKIP_TAGS[root.tagName]) return;
    var walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, null);
    var node;
    while ((node = walker.nextNode())) {
      if (node.parentNode && !SKIP_TAGS[node.parentNode.tagName]) queue.push(node);
    }
  }

  function flush() {
    scheduled = false;
    var budget = 4000;
    while (queueHead < queue.length && budget-- > 0) {
      var item = queue[queueHead++];
      if (item.nodeType === 3) processText(item);
      else if (item.nodeType === 1) walk(item);
    }
    if (queueHead < queue.length) {
      schedule();
    } else {
      queue.length = 0;
      queueHead = 0;
    }
  }

  function schedule() {
    if (scheduled) return;
    scheduled = true;
    if (window.requestAnimationFrame) window.requestAnimationFrame(flush);
    else setTimeout(flush, 16);
  }

  try {
    var observer = new MutationObserver(function (mutations) {
      for (var i = 0; i < mutations.length; i++) {
        var mutation = mutations[i];
        if (mutation.type === 'characterData') {
          queue.push(mutation.target);
        } else {
          for (var j = 0; j < mutation.addedNodes.length; j++) {
            queue.push(mutation.addedNodes[j]);
          }
        }
      }
      if (queue.length > queueHead) schedule();
    });
    if (document.documentElement) {
      observer.observe(document.documentElement, {
        subtree: true, childList: true, characterData: true
      });
    }
    function initialScan() {
      walk(document.body || document.documentElement);
    }
    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', initialScan);
    } else {
      initialScan();
    }
  } catch (e) {
  }

  // ------------------------------------------------------------ RPG Maker MV/MZ

  function wrapMethod(owner, name, transform) {
    if (!owner || typeof owner[name] !== 'function') return false;
    if (owner[name].__asarboxWrapped) return true;
    var original = owner[name];
    var wrapped = function () {
      var first = arguments.length > 0 ? arguments[0] : null;
      if (typeof first === 'string') {
        var args = Array.prototype.slice.call(arguments);
        args[0] = transform(first);
        return original.apply(this, args);
      }
      return original.apply(this, arguments);
    };
    wrapped.__asarboxWrapped = true;
    owner[name] = wrapped;
    return true;
  }

  function hookRpgMaker() {
    var base = window.Window_Base ? window.Window_Base.prototype : null;
    var command = window.Window_Command ? window.Window_Command.prototype : null;
    var bitmap = window.Bitmap ? window.Bitmap.prototype : null;
    wrapMethod(base, 'convertEscapeCharacters', translate);
    wrapMethod(command, 'addCommand', translate);
    wrapMethod(bitmap, 'drawText', translate);
    wrapMethod(bitmap, 'measureTextWidth', translate);
    return !!(base || command || bitmap);
  }

  if (!hookRpgMaker()) {
    var tries = 0;
    var timer = setInterval(function () {
      tries++;
      if (hookRpgMaker() || tries > 60) clearInterval(timer);
    }, 500);
    window.addEventListener('load', hookRpgMaker);
  }

  console.log('[AsarBox] 汉化已开启，词典 ' + (CONFIG.count || 0) + ' 条');
})();
