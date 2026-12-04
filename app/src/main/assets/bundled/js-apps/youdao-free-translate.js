/**
 * 有道翻译（网页版）— 元书脚本的中州鹅 JS App 适配版
 *
 * 原脚本：翻译-免密钥.js；使用有道网页翻译服务，无需个人 API 密钥。
 *
 * 用法：选中文字后打开工具，或在面板输入／手动粘贴；
 * 选择目标语言 → 翻译（原文、译文同时显示）→ 确认上屏。关闭会撤销临时预览。
 * 不自动读取剪贴板，不在打开面板时发送请求。
 *
 * 支持前缀：中 英 日 韩 法 德 俄 西，后接空格或冒号。
 * 例如「英 你好」「日：你好」。有前缀时优先于下拉选择。
 * 自动模式交给接口判断方向，不保证任意语言两两互译。
 * 点击翻译后向 fanyi.youdao.com 建立临时匿名会话，再向 dict.youdao.com 发送文本；
 * 网页接口可能变化或限流，本脚本不会自动重试或切换到其它服务。
 */

(function () {
  'use strict';

  const LANGUAGE_VALUES = [
    ['auto', 'auto'], ['zhCHS', 'zh-CHS'], ['en', 'en'], ['ja', 'ja'],
    ['ko', 'ko'], ['fr', 'fr'], ['de', 'de'], ['ru', 'ru'], ['es', 'es']
  ];
  const STRINGS = {
    en: {
      name: 'Youdao Translate (Web)', close: 'Close',
      sourceAuto: 'Detect language', original: 'Original text', placeholder: 'Type or paste text, for example: 英 你好',
      result: 'Translation', previewUnavailable: 'This editor cannot show a temporary preview. Review the translation here, then confirm to insert it.',
      clear: 'Clear', translate: 'Translate', retranslate: 'Again', reuse: 'Use', replace: 'Apply', insert: 'Apply',
      changed: 'The text or language changed. Translate again before inserting.', empty: 'Enter text to translate.', failed: 'Translation failed: ',
      defaultTarget: 'Default target language', settingHint: 'No API key. Prefixes such as “英 你好” take priority. The web service may be limited.',
      rateLimited: 'The public service rate limit was reached. Try again later; this does not mean the selected language is unsupported.', http: 'HTTP status ', badJson: 'The service returned invalid JSON.', badFormat: 'The service response format is invalid.', noResult: 'The service returned no valid translation.', serviceCode: 'Service error code ', sessionUnsupported: 'Update the app to use the temporary session required by Youdao.',
      languages: {auto:'Auto',zhCHS:'Simplified Chinese',en:'English',ja:'Japanese',ko:'Korean',fr:'French',de:'German',ru:'Russian',es:'Spanish'}
    },
    zhCN: {
      name: '有道翻译（网页版）', close: '关闭',
      sourceAuto: '自动识别', original: '原文', placeholder: '输入或粘贴文本，例如：英 你好',
      result: '译文', previewUnavailable: '当前输入框不支持临时预览；请在此核对译文，确认后再写入。',
      clear: '清空', translate: '翻译', retranslate: '再译', reuse: '作原文', replace: '替换', insert: '插入',
      changed: '文本或语言已改变，请重新翻译后再确认上屏。', empty: '请输入要翻译的文本。', failed: '翻译失败：',
      defaultTarget: '默认目标语言', settingHint: '无需个人密钥；前缀（如“英 你好”）优先。有道网页接口可能变化或限流。',
      rateLimited: '公开接口触发频率限制，请稍后再试；这不表示所选语言不受支持。', http: 'HTTP 状态码 ', badJson: '接口返回的内容不是有效 JSON，服务可能暂不可用。', badFormat: '接口返回格式异常。', noResult: '接口没有返回有效译文。', serviceCode: '接口返回错误码 ', sessionUnsupported: '当前应用版本不支持有道翻译所需的临时会话，请更新应用。',
      languages: {auto:'自动',zhCHS:'简体中文',en:'英语',ja:'日语',ko:'韩语',fr:'法语',de:'德语',ru:'俄语',es:'西班牙语'}
    },
    zhTW: {
      name: '有道翻譯（網頁版）', close: '關閉',
      sourceAuto: '自動偵測', original: '原文', placeholder: '輸入或貼上文字，例如：英 你好',
      result: '譯文', previewUnavailable: '目前輸入框不支援暫時預覽；請在此核對譯文，確認後再寫入。',
      clear: '清除', translate: '翻譯', retranslate: '再譯', reuse: '作原文', replace: '取代', insert: '插入',
      changed: '文字或語言已變更，請重新翻譯後再確認寫入。', empty: '請輸入要翻譯的文字。', failed: '翻譯失敗：',
      defaultTarget: '預設目標語言', settingHint: '無需個人金鑰；前綴（如「英 你好」）優先。有道網頁介面可能變更或限流。',
      rateLimited: '公開介面觸發頻率限制，請稍後再試；這不表示所選語言不受支援。', http: 'HTTP 狀態碼 ', badJson: '介面回傳的內容不是有效 JSON。', badFormat: '介面回傳格式異常。', noResult: '介面沒有回傳有效譯文。', serviceCode: '介面回傳錯誤碼 ', sessionUnsupported: '目前應用程式版本不支援有道翻譯所需的臨時工作階段，請更新應用程式。',
      languages: {auto:'自動',zhCHS:'簡體中文',en:'英語',ja:'日語',ko:'韓語',fr:'法語',de:'德語',ru:'俄語',es:'西班牙語'}
    }
  };
  const PREFIXES = {
    '中': 'zh-CHS', '英': 'en', '日': 'ja', '韩': 'ko',
    '法': 'fr', '德': 'de', '俄': 'ru', '西': 'es'
  };
  let result = '';
  let resultKey = '';
  let openedWithSelection = false;

  function stringsFor(locale) {
    const tag = String(locale || 'en').toLowerCase().replace(/_/g, '-');
    if (tag === 'zh-tw' || tag === 'zh-hk' || tag.startsWith('zh-hant')) return STRINGS.zhTW;
    if (tag.startsWith('zh')) return STRINGS.zhCN;
    return STRINGS.en;
  }

  function languagesFor(t) {
    return LANGUAGE_VALUES.map(function (item) {
      return {label: t.languages[item[0]], value: item[1]};
    });
  }

  function validTarget(value) {
    return LANGUAGE_VALUES.some(function (item) { return item[1] === value; }) ? value : 'auto';
  }

  function requestInput(input, target) {
    // 必须有分隔符，避免把「英语很好」「中文测试」的首字误删。
    const prefix = /^([中英日韩法德俄西])(?:\s+|[:：])([\s\S]*)$/.exec(input.trimStart());
    return {
      text: (prefix ? prefix[2] : input).trim(),
      target: prefix ? PREFIXES[prefix[1]] : target
    };
  }

  function panel(input, target, message, isError) {
    const t = stringsFor(foxy.locale);
    const children = [
      {type: 'header', gap: 4, children: [
        {type: 'text', text: t.name, size: 20, bold: true, weight: 1},
        {type: 'button', id: 'close', label: t.close, style: 'text', icon: 'close', iconOnly: true}
      ]},
      {type: 'row', gap: 6, children: [
        {type: 'text', text: t.sourceAuto, size: 14, bold: true, weight: 1},
        {type: 'text', text: '→', size: 16, muted: true},
        {type: 'select', id: 'target', options: languagesFor(t), value: target, weight: 2, height: 48}
      ]},
      {type: 'input', id: 'input', label: t.original, labelPlacement: 'top',
        multiline: true, value: input, placeholder: t.placeholder, height: result ? 84 : 112}
    ];
    if (message) children.push({
      type: 'text', text: message, size: 12, muted: !isError,
      tone: isError ? 'error' : '', maxLines: 3
    });
    if (result) children.push({
      type: 'input', id: 'result', label: t.result, labelPlacement: 'top',
      multiline: true, readOnly: true, value: result, height: 84
    });
    const buttons = [
      {type: 'button', id: 'clear', label: t.clear, style: 'text'}
    ];
    if (result) buttons.push({type: 'button', id: 'use_result', label: t.reuse, style: 'text'});
    buttons.push(
      {type: 'button', id: 'translate', label: result ? t.retranslate : t.translate,
        style: result ? 'tonal' : 'filled'}
    );
    if (result) buttons.push({
      type: 'button', id: 'confirm', label: openedWithSelection ? t.replace : t.insert,
      style: 'filled'
    });
    children.push({type: 'actions', children: buttons});
    return foxy.ui.dialog.show({
      maxWidth: 380, maxHeight: 440,
      layout: {type: 'column', gap: 8, children: children}
    });
  }

  async function clearResult() {
    result = '';
    resultKey = '';
    await foxy.editor.clearComposition();
  }

  // The public webpage uses MD5 and AES-CBC to encode responses. These functions
  // handle only public, server-provided protocol values; they do not access user secrets.
  function utf8Bytes(value) {
    const encoded = encodeURIComponent(String(value));
    const bytes = [];
    for (let i = 0; i < encoded.length; i++) {
      if (encoded[i] === '%') {
        bytes.push(parseInt(encoded.slice(i + 1, i + 3), 16));
        i += 2;
      } else bytes.push(encoded.charCodeAt(i));
    }
    return bytes;
  }

  function md5Bytes(value) {
    const input = utf8Bytes(value);
    const length = input.length;
    const padded = new Uint8Array(Math.ceil((length + 9) / 64) * 64);
    padded.set(input);
    padded[length] = 0x80;
    const low = (length * 8) >>> 0;
    const high = Math.floor(length / 0x20000000) >>> 0;
    for (let i = 0; i < 4; i++) {
      padded[padded.length - 8 + i] = (low >>> (i * 8)) & 255;
      padded[padded.length - 4 + i] = (high >>> (i * 8)) & 255;
    }
    const shifts = [7, 12, 17, 22, 5, 9, 14, 20, 4, 11, 16, 23, 6, 10, 15, 21];
    let h0 = 0x67452301, h1 = 0xefcdab89, h2 = 0x98badcfe, h3 = 0x10325476;
    for (let offset = 0; offset < padded.length; offset += 64) {
      const words = new Int32Array(16);
      for (let i = 0; i < 16; i++) {
        const p = offset + i * 4;
        words[i] = padded[p] | (padded[p + 1] << 8) | (padded[p + 2] << 16) | (padded[p + 3] << 24);
      }
      let a = h0, b = h1, c = h2, d = h3;
      for (let i = 0; i < 64; i++) {
        let f, g;
        if (i < 16) { f = (b & c) | (~b & d); g = i; }
        else if (i < 32) { f = (d & b) | (~d & c); g = (5 * i + 1) % 16; }
        else if (i < 48) { f = b ^ c ^ d; g = (3 * i + 5) % 16; }
        else { f = c ^ (b | ~d); g = (7 * i) % 16; }
        const shift = shifts[(i >>> 4) * 4 + (i % 4)];
        const sum = (a + f + Math.floor(Math.abs(Math.sin(i + 1)) * 4294967296) + words[g]) | 0;
        const next = (b + ((sum << shift) | (sum >>> (32 - shift)))) | 0;
        a = d; d = c; c = b; b = next;
      }
      h0 = (h0 + a) | 0; h1 = (h1 + b) | 0;
      h2 = (h2 + c) | 0; h3 = (h3 + d) | 0;
    }
    const out = [];
    [h0, h1, h2, h3].forEach(function (word) {
      for (let i = 0; i < 4; i++) out.push((word >>> (i * 8)) & 255);
    });
    return out;
  }

  function hexBytes(bytes) {
    return bytes.map(function (b) { return b.toString(16).padStart(2, '0'); }).join('');
  }

  function base64ToBytes(text) {
    const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
    const value = String(text).replace(/-/g, '+').replace(/_/g, '/').replace(/\s/g, '');
    if (!/^[A-Za-z0-9+/]*={0,2}$/.test(value) || value.length % 4 === 1) throw new Error('Invalid base64');
    const unpadded = value.replace(/=+$/, '');
    const output = [];
    let accumulator = 0, bits = 0;
    for (let i = 0; i < unpadded.length; i++) {
      accumulator = (accumulator << 6) | alphabet.indexOf(unpadded[i]);
      bits += 6;
      if (bits >= 8) {
        bits -= 8;
        output.push((accumulator >>> bits) & 255);
      }
    }
    return output;
  }

  function bytesToBase64(bytes) {
    const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
    let output = '';
    for (let i = 0; i < bytes.length; i += 3) {
      const n = (bytes[i] << 16) | ((bytes[i + 1] || 0) << 8) | (bytes[i + 2] || 0);
      output += alphabet[(n >>> 18) & 63] + alphabet[(n >>> 12) & 63] +
        (i + 1 < bytes.length ? alphabet[(n >>> 6) & 63] : '=') +
        (i + 2 < bytes.length ? alphabet[n & 63] : '=');
    }
    return output;
  }

  function gfMultiply(a, b) {
    let out = 0;
    for (let i = 0; i < 8; i++) {
      if (b & 1) out ^= a;
      a = ((a << 1) ^ (a & 128 ? 0x11b : 0)) & 255;
      b >>>= 1;
    }
    return out;
  }

  const aesSbox = new Uint8Array(256);
  const aesInverseSbox = new Uint8Array(256);
  for (let value = 0; value < 256; value++) {
    let inverse = 0;
    if (value) {
      let base = value, power = 254;
      inverse = 1;
      while (power) {
        if (power & 1) inverse = gfMultiply(inverse, base);
        base = gfMultiply(base, base);
        power >>>= 1;
      }
    }
    let mapped = inverse ^ 0x63;
    for (let shift = 1; shift <= 4; shift++) {
      mapped ^= ((inverse << shift) | (inverse >>> (8 - shift))) & 255;
    }
    aesSbox[value] = mapped;
    aesInverseSbox[mapped] = value;
  }

  const aesMul9 = new Uint8Array(256), aesMul11 = new Uint8Array(256);
  const aesMul13 = new Uint8Array(256), aesMul14 = new Uint8Array(256);
  for (let i = 0; i < 256; i++) {
    aesMul9[i] = gfMultiply(i, 9); aesMul11[i] = gfMultiply(i, 11);
    aesMul13[i] = gfMultiply(i, 13); aesMul14[i] = gfMultiply(i, 14);
  }

  function aesExpandKey(key) {
    const expanded = new Uint8Array(176);
    expanded.set(key);
    let used = 16, rcon = 1;
    const t = new Uint8Array(4);
    while (used < expanded.length) {
      for (let i = 0; i < 4; i++) t[i] = expanded[used - 4 + i];
      if (used % 16 === 0) {
        const first = t[0];
        t[0] = aesSbox[t[1]] ^ rcon; t[1] = aesSbox[t[2]];
        t[2] = aesSbox[t[3]]; t[3] = aesSbox[first];
        rcon = gfMultiply(rcon, 2);
      }
      for (let i = 0; i < 4; i++) {
        expanded[used] = expanded[used - 16] ^ t[i];
        used++;
      }
    }
    return expanded;
  }

  function decryptAesCbc(ciphertext, key, iv) {
    if (key.length !== 16 || iv.length !== 16 || ciphertext.length === 0 || ciphertext.length % 16) {
      throw new Error('Invalid encrypted response');
    }
    const expanded = aesExpandKey(key);
    const output = new Uint8Array(ciphertext.length);
    let previous = iv;
    function addKey(state, round) {
      for (let i = 0; i < 16; i++) state[i] ^= expanded[round * 16 + i];
    }
    function inverseShift(state) {
      const old = state.slice();
      for (let row = 1; row < 4; row++) {
        for (let col = 0; col < 4; col++) state[col * 4 + row] = old[((col - row + 4) % 4) * 4 + row];
      }
    }
    for (let offset = 0; offset < ciphertext.length; offset += 16) {
      const block = ciphertext.slice(offset, offset + 16);
      const state = new Uint8Array(block);
      addKey(state, 10);
      for (let round = 9; round >= 0; round--) {
        inverseShift(state);
        for (let i = 0; i < 16; i++) state[i] = aesInverseSbox[state[i]];
        addKey(state, round);
        if (round > 0) {
          for (let col = 0; col < 4; col++) {
            const p = col * 4, a = state[p], b = state[p + 1], c = state[p + 2], d = state[p + 3];
            state[p] = aesMul14[a] ^ aesMul11[b] ^ aesMul13[c] ^ aesMul9[d];
            state[p + 1] = aesMul9[a] ^ aesMul14[b] ^ aesMul11[c] ^ aesMul13[d];
            state[p + 2] = aesMul13[a] ^ aesMul9[b] ^ aesMul14[c] ^ aesMul11[d];
            state[p + 3] = aesMul11[a] ^ aesMul13[b] ^ aesMul9[c] ^ aesMul14[d];
          }
        }
      }
      for (let i = 0; i < 16; i++) output[offset + i] = state[i] ^ previous[i];
      previous = block;
    }
    const padding = output[output.length - 1];
    if (padding < 1 || padding > 16 || !output.slice(output.length - padding).every(function (b) { return b === padding; })) {
      throw new Error('Invalid response padding');
    }
    return output.slice(0, output.length - padding);
  }

  const WEB_HOST = 'https://dict.youdao.com';
  // Public signing parameter used by Youdao's webpage to fetch per-request values.
  const WEB_KEY_GETTER = 'yU5nT5dK3eZ1pI4j';
  const WEB_HEADERS = {
    'Origin': 'https://fanyi.youdao.com',
    'Referer': 'https://fanyi.youdao.com/',
    'User-Agent': 'Mozilla/5.0'
  };

  function webParams(key) {
    const time = String(Date.now());
    return {
      sign: hexBytes(md5Bytes('client=fanyideskweb&mysticTime=' + time + '&product=webfanyi&key=' + key)),
      client: 'fanyideskweb', product: 'webfanyi', appVersion: '12.0.0', vendor: 'web',
      pointParam: 'client,mysticTime,product', mysticTime: time, keyfrom: 'fanyi.web',
      mid: '1', screen: '1', model: '1', network: 'wifi', abtest: '0', yduuid: 'abcdefg'
    };
  }

  function formEncode(values) {
    function encode(value) {
      return encodeURIComponent(String(value)).replace(/[!'()*]/g, function (char) {
        return '%' + char.charCodeAt(0).toString(16).toUpperCase();
      }).replace(/%20/g, '+');
    }
    return Object.keys(values).map(function (key) {
      return encode(key) + '=' + encode(values[key]);
    }).join('&');
  }

  function parseResponse(raw, t) {
    const response = JSON.parse(raw);
    if (!response || response.status !== 200) {
      const status = response && response.status;
      if (status === 411 || status === 429) throw new Error(t.rateLimited);
      throw new Error(t.http + (status || 'No response'));
    }
    return String(response.body || '').trim();
  }

  function checkServiceCode(data, t) {
    if (!data || typeof data !== 'object' || Array.isArray(data)) throw new Error(t.badFormat);
    const code = data.code !== undefined ? data.code : data.errorCode;
    if (String(code) === '411' || String(code) === '429') throw new Error(t.rateLimited);
    if (code !== undefined && String(code) !== '0') {
      throw new Error(t.serviceCode + String(code).slice(0, 40));
    }
  }

  async function translate(text, target, t) {
    if (!foxy.capabilities || !foxy.capabilities.http || !foxy.capabilities.http.sessionCookies) {
      throw new Error(t.sessionUnsupported);
    }
    // The website issues an anonymous session cookie; the host keeps it only for this App session.
    parseResponse(await foxy.http.request({
      url: 'https://fanyi.youdao.com/', method: 'GET', headers: WEB_HEADERS,
      sessionCookies: true, timeoutMs: 30000
    }), t);
    // Fetch public, temporary protocol values only after the user presses Translate.
    const keyQuery = formEncode(Object.assign({keyid: 'webfanyi-key-getter-2025'}, webParams(WEB_KEY_GETTER)));
    const keyResponse = parseResponse(await foxy.http.request({
      url: WEB_HOST + '/webtranslate/key?' + keyQuery,
      method: 'GET', headers: WEB_HEADERS, sessionCookies: true, timeoutMs: 30000
    }), t);
    let keyData;
    try { keyData = JSON.parse(keyResponse); } catch (_) { throw new Error(t.badJson); }
    checkServiceCode(keyData, t);
    const keys = keyData.data;
    if (!keys || ['secretKey', 'aesKey', 'aesIv'].some(function (name) {
      return typeof keys[name] !== 'string' || !keys[name] || keys[name].length > 1024;
    })) throw new Error(t.badFormat);

    const fields = Object.assign({i: text, from: 'auto', to: target, dictResult: 'true', keyid: 'webfanyi'},
      webParams(keys.secretKey));
    const encrypted = parseResponse(await foxy.http.request({
      url: WEB_HOST + '/webtranslate', method: 'POST',
      headers: Object.assign({'Content-Type': 'application/x-www-form-urlencoded'}, WEB_HEADERS),
      body: formEncode(fields), sessionCookies: true, timeoutMs: 30000
    }), t);
    let data;
    try {
      if (encrypted.startsWith('{')) data = JSON.parse(encrypted);
      else {
        if (encrypted.length > 1024 * 1024) throw new Error('Response too large');
        const decrypted = decryptAesCbc(base64ToBytes(encrypted), md5Bytes(keys.aesKey), md5Bytes(keys.aesIv));
        data = JSON.parse(foxy.binary.base64Utf8(bytesToBase64(decrypted)));
      }
    } catch (_) { throw new Error(t.badFormat); }
    checkServiceCode(data, t);
    const rows = data.translateResult;
    if (!Array.isArray(rows) || !rows.length || !rows.every(function (row) {
      return Array.isArray(row) && row.length && row.every(function (part) {
        return part && typeof part.tgt === 'string';
      });
    })) throw new Error(t.noResult);
    let translated = '';
    rows.forEach(function (row, index) {
      if (index > 0 && !/[\r\n]$/.test(translated)) translated += '\n';
      translated += row.map(function (part) { return part.tgt; }).join('');
    });
    translated = translated.trim();
    if (!translated) throw new Error(t.noResult);
    return translated;
  }

  foxy.plugin.register({
    id: 'youdao-free-translate',
    name: stringsFor(foxy.locale).name,
    version: '1.1.0',
    hosts: ['fanyi.youdao.com', 'dict.youdao.com'],
    features: [],
    configure: function (ui, locale) {
      const t = stringsFor(locale);
      ui.select('defaultTarget', t.defaultTarget, languagesFor(t), 'auto', {
        description: t.settingHint
      });
    }
  });

  foxy.app.register({
    id: 'youdao_translate',
    label: stringsFor(foxy.locale).name,
    permissions: ['editor.read_selection', 'editor.composition', 'editor.commit', 'network.request'],
    onOpen: async function (context) {
      const event = context.event;
      const t = stringsFor(foxy.locale);
      const values = context.values || {};
      let input = typeof values.input === 'string' ? values.input : '';
      let target = validTarget(values.target);
      try {
        if (event === 'close' || event === 'cancel' || event === 'dismiss') {
          await clearResult();
          openedWithSelection = false;
          return {close: true};
        }
        if (event === 'open') {
          result = '';
          resultKey = '';
          target = validTarget((context.settings || {}).defaultTarget);
          input = String(await foxy.editor.getSelection() || '');
          openedWithSelection = input.trim().length > 0;
          return panel(input, target);
        }
        const key = JSON.stringify([input, target]);
        if (result && resultKey !== key) await clearResult();
        if (event === 'clear') {
          await clearResult();
          return panel('', target);
        }
        if (event === 'use_result' && result) {
          const nextInput = result;
          await clearResult();
          return panel(nextInput, target);
        }
        if (event === 'confirm') {
          if (!result || resultKey !== key) {
            return panel(input, target, t.changed, true);
          }
          await foxy.editor.commit(result);
          result = '';
          resultKey = '';
          openedWithSelection = false;
          return {close: true};
        }
        if (event !== 'translate') return panel(input, target);
        await clearResult();
        const request = requestInput(input, target);
        if (!request.text) return panel(input, target, t.empty, true);
        const translated = await translate(request.text, request.target, t);
        result = translated;
        resultKey = key;
        let previewUnavailable = false;
        // The panel result is authoritative. Some editors reject composing text even though
        // they still accept a final commit, so a failed temporary preview must not discard a
        // successful network translation.
        try {
          await foxy.editor.setComposition(translated);
        } catch (_) { previewUnavailable = true; }
        return panel(input, target, previewUnavailable ? t.previewUnavailable : '');
      } catch (error) {
        result = '';
        resultKey = '';
        // 回填或渲染失败后尽量撤回预览；失效会话由宿主负责兜底恢复。
        try { await foxy.editor.clearComposition(); } catch (_) {}
        const message = String(error && error.message ? error.message : error).slice(0, 180);
        return panel(input, target, t.failed + message, true);
      }
    }
  });
})();
