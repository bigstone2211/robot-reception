// 各画面で共通の処理（ロボット体験 受付システム API 仕様書 準拠）
'use strict';

var App = (function () {
  var DEFAULT_API = 'https://robot-kiosk.rione.workers.dev';
  var GATHER_MIN = 5; // 時間枠の何分前に集合か（整理券・画面の案内用）
  var NOTES = [
    '時間を過ぎると順番待ちに回る場合があります',
    'お呼び出し状況は会場の表示でご確認ください',
  ];

  // ------------------------------------------------------------ 接続設定
  // 発券機アプリ（Android）の中ではアプリの設定を使い、ブラウザでは端末ごとに localStorage に保存する
  function host() {
    return window.KioskPrinter && typeof window.KioskPrinter.getConfig === 'function' ? window.KioskPrinter : null;
  }
  function getConfig() {
    var h = host();
    if (h) {
      try { var c = JSON.parse(h.getConfig()); return { api: (c.api || DEFAULT_API).replace(/\/+$/, ''), token: c.token || '', reserveUrl: c.reserveUrl || '' }; } catch (e) { /* 下へ */ }
    }
    return {
      api: (localStorage.getItem('rk.api') || DEFAULT_API).replace(/\/+$/, ''),
      token: localStorage.getItem('rk.token') || '',
      reserveUrl: localStorage.getItem('rk.reserveUrl') || '', // スマホ予約サイトの URL（発券機の最初の画面に QR で出す）
    };
  }
  function setConfig(api, token) {
    localStorage.setItem('rk.api', (api || DEFAULT_API).trim().replace(/\/+$/, ''));
    localStorage.setItem('rk.token', (token || '').trim());
  }
  function isConfigured() { return !!getConfig().token; }

  // ------------------------------------------------------------ 時刻
  var offset = 0; // サーバー時刻 - 端末時刻（ms）
  function now() { return Date.now() + offset; }
  // 日本時間の各部分
  function jstParts(ms) {
    var d = new Date(ms + 9 * 3600 * 1000);
    return { h: d.getUTCHours(), m: d.getUTCMinutes(), s: d.getUTCSeconds(), y: d.getUTCFullYear(), mo: d.getUTCMonth() + 1, d: d.getUTCDate() };
  }
  function p2(n) { return (n < 10 ? '0' : '') + n; }
  function hm(ms) { var p = jstParts(ms); return p2(p.h) + ':' + p2(p.m); }
  function ymdhm(ms) { var p = jstParts(ms); return p.y + '/' + p2(p.mo) + '/' + p2(p.d) + ' ' + p2(p.h) + ':' + p2(p.m); }
  function nowHm() { return hm(now()); }
  function nowMin() { var p = jstParts(now()); return p.h * 60 + p.m + p.s / 60; }
  function hmToMin(s) { var a = s.split(':'); return Number(a[0]) * 60 + Number(a[1]); }
  function minToHm(m) { return p2(Math.floor(m / 60)) + ':' + p2(m % 60); }
  function ts(iso) { return iso ? Date.parse(iso) : null; }
  function gatherAt(t) { return t.slotTime ? minToHm(hmToMin(t.slotTime) - GATHER_MIN) : null; }

  // ------------------------------------------------------------ API
  function api(path, body) {
    var c = getConfig();
    var opt = { headers: { Authorization: 'Bearer ' + c.token } };
    if (body !== undefined) {
      opt.method = 'POST';
      opt.headers['Content-Type'] = 'application/json';
      opt.body = JSON.stringify(body);
    }
    return fetch(c.api + path, opt).then(function (res) {
      return res.json().catch(function () { return {}; }).then(function (data) {
        if (!res.ok) {
          var msg = data.error || ('エラー (' + res.status + ')');
          if (res.status === 401) msg = 'トークンが正しくありません。接続設定を確認してください';
          if (res.status === 403) msg = 'この端末のトークンではできない操作です（スタッフ用トークンが必要）';
          var e = new Error(msg); e.status = res.status; throw e;
        }
        return data;
      });
    });
  }

  // ------------------------------------------------------------ 状態の取得（2 秒ごと、変化があったときだけ通知）
  var listeners = [];
  var state = null;
  var polling = false;
  var failCount = 0;
  var timer = null;
  function onState(fn) {
    listeners.push(fn);
    if (state) fn(state);
    if (!polling) { polling = true; poll(); }
  }
  function refresh() { return poll(true); }
  function poll(force) {
    clearTimeout(timer);
    if (!isConfigured()) {
      showLost('接続設定がありません（トークン未設定）');
      timer = setTimeout(poll, 3000);
      return Promise.resolve();
    }
    var q = state && !force ? '?since=' + state.version : '';
    return api('/api/state' + q).then(function (s) {
      failCount = 0;
      hideLost();
      if (s.serverTime) offset = Date.parse(s.serverTime) - Date.now();
      if (!s.unchanged) {
        state = s;
        listeners.forEach(function (f) { f(s); });
      }
    }).catch(function (e) {
      failCount++;
      if (e.status === 401 || failCount >= 2) showLost(e.status === 401 ? e.message : 'サーバーに接続できません。再接続しています…');
    }).then(function () { timer = setTimeout(poll, 2000); });
  }
  function showLost(msg) {
    var d = document.querySelector('.conn-lost');
    if (!d) { d = document.createElement('div'); d.className = 'conn-lost'; document.body.appendChild(d); }
    d.textContent = msg;
  }
  function hideLost() { var d = document.querySelector('.conn-lost'); if (d) d.remove(); }

  // ------------------------------------------------------------ 表示の補助
  function toast(msg, isError) {
    document.querySelectorAll('.toast').forEach(function (t) { t.remove(); });
    var d = document.createElement('div');
    d.className = 'toast' + (isError ? ' error' : '');
    d.textContent = msg;
    document.body.appendChild(d);
    setTimeout(function () { d.remove(); }, isError ? 4000 : 2500);
  }
  // 操作して、成功したらすぐ状態を取り直す
  function run(fn, okMsg) {
    return Promise.resolve().then(fn).then(function (r) {
      if (okMsg) toast(typeof okMsg === 'function' ? okMsg(r) : okMsg);
      refresh();
      return r;
    }).catch(function (e) { toast(e.message, true); return null; });
  }
  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
  }
  // 整理券の QR の中身は呼出状況ページの URL だけ（BHT 読み取り仕様）
  function statusUrl(t) { return String(getConfig().api).replace(/\/+$/, '') + '/t/' + t.publicKey; }
  // 整理券 QR 仕様（BHT 読み取り側）: 誤り訂正 M・四方に 4 セルの余白
  function qrSvg(text, cell) {
    var qr = qrcode(0, 'M');
    qr.addData(text, 'Byte');
    qr.make();
    return qr.createSvgTag({ cellSize: cell || 4, margin: 4, scalable: true });
  }
  function boothName(id) {
    return liveBoothName(id) || id;
  }
  // いま /api/state で見えている体験名（画面に出している名前）。見つからなければ空
  function liveBoothName(id) {
    if (!state || !state.booths) return '';
    var b = state.booths.filter(function (x) { return x.id === id; })[0];
    return b && b.name ? b.name : '';
  }

  // ------------------------------------------------------------ 整理券の印刷
  // 印刷用のデータ（発券機アプリの TicketRenderer と ticket.html の共通形式）
  function printData(t, bName, eventName) {
    var exp = state && state.config ? state.config.experienceMinutes : 5;
    return {
      eventName: eventName || (state && state.config ? state.config.eventName : ''),
      ticket: {
        no: t.code, booth: t.boothId, slot: t.slotTime, people: t.people,
        adults: t.people - (t.children || 0), children: t.children || 0,
        gatherAt: gatherAt(t), issuedAt: ts(t.issuedAt), issuedText: ymdhm(ts(t.issuedAt)),
        source: t.source,
      },
      // 画面に出している名前を優先する（発行 API の boothName は初期名「体験A」のままのことがある）
      booth: { name: liveBoothName(t.boothId) || bName || t.boothId, minutes: exp },
      notes: NOTES,
      statusUrl: statusUrl(t),
    };
  }
  function printTicket(t, bName, eventName) {
    var data = printData(t, bName, eventName);
    var h = host();
    if (h && typeof h.printTicket === 'function') { h.printTicket(JSON.stringify(data)); return; }
    localStorage.setItem('rk.print', JSON.stringify(data));
    document.querySelectorAll('iframe.print-frame').forEach(function (f) { f.remove(); });
    var f = document.createElement('iframe');
    f.className = 'print-frame';
    f.src = 'ticket.html?print=1';
    document.body.appendChild(f);
  }

  // ------------------------------------------------------------ 呼出音
  var audio = null;
  function chime() {
    try {
      audio = audio || new (window.AudioContext || window.webkitAudioContext)();
      var t0 = audio.currentTime;
      [[880, 0], [659, 0.45]].forEach(function (x) {
        var o = audio.createOscillator(), g = audio.createGain();
        o.type = 'sine'; o.frequency.value = x[0];
        g.gain.setValueAtTime(0.0001, t0 + x[1]);
        g.gain.exponentialRampToValueAtTime(0.5, t0 + x[1] + 0.02);
        g.gain.exponentialRampToValueAtTime(0.0001, t0 + x[1] + 0.9);
        o.connect(g); g.connect(audio.destination);
        o.start(t0 + x[1]); o.stop(t0 + x[1] + 1);
      });
    } catch (e) { /* 音が出せない端末では無視 */ }
  }
  function unlockAudio() {
    audio = audio || new (window.AudioContext || window.webkitAudioContext)();
    if (audio.state === 'suspended') audio.resume();
  }

  function modal(html, onMount) {
    var back = document.createElement('div');
    back.className = 'modal-back';
    back.innerHTML = '<div class="modal">' + html + '</div>';
    document.body.appendChild(back);
    var close = function () { back.remove(); };
    back.addEventListener('click', function (e) { if (e.target === back) close(); });
    if (onMount) onMount(back.querySelector('.modal'), close);
    return close;
  }

  // 接続設定のダイアログ（ブラウザで開く画面用）
  function setupDialog(tokenLabel) {
    var c = getConfig();
    modal('<h3>接続設定</h3>' +
      '<p style="margin:0 0 6px">サーバー URL</p><input id="su" style="width:100%;font-size:16px;padding:6px" value="' + esc(c.api) + '">' +
      '<p style="margin:12px 0 6px">' + esc(tokenLabel || 'トークン') + '</p><input id="st" type="password" style="width:100%;font-size:16px;padding:6px" value="' + esc(c.token) + '" autocomplete="off">' +
      '<div class="actions"><button class="btn" data-x>閉じる</button><button class="btn blue" data-ok>保存</button></div>',
    function (m, close) {
      m.querySelector('[data-x]').onclick = close;
      m.querySelector('[data-ok]').onclick = function () {
        setConfig(m.querySelector('#su').value, m.querySelector('#st').value);
        close();
        api('/api/state').then(function () { toast('接続できました'); setTimeout(function () { location.reload(); }, 600); })
          .catch(function (e) { toast(e.message, true); });
      };
    });
  }

  var STATUS_LABEL = { waiting: '待ち', called: '呼出中', in_booth: '体験中', done: '体験済', absent: '不在', cancelled: '取消' };
  var BOOTH_LABEL = { idle: '空き', running: '体験中', prep: '準備中', stop: '停止' };

  return {
    onState: onState, refresh: refresh, api: api, run: run, toast: toast, now: now, hm: hm, ymdhm: ymdhm,
    nowHm: nowHm, nowMin: nowMin, hmToMin: hmToMin, minToHm: minToHm, ts: ts, gatherAt: gatherAt,
    esc: esc, statusUrl: statusUrl, qrSvg: qrSvg, printTicket: printTicket, printData: printData, boothName: boothName,
    chime: chime, unlockAudio: unlockAudio, modal: modal, setupDialog: setupDialog,
    getConfig: getConfig, setConfig: setConfig, isConfigured: isConfigured, inApp: function () { return !!host(); },
    STATUS_LABEL: STATUS_LABEL, BOOTH_LABEL: BOOTH_LABEL, NOTES: NOTES,
    state: function () { return state; },
  };
})();
