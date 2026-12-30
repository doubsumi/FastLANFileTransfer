(function (global) {
  "use strict";

  /**
   * Browser online-source client for the qingzhou-relay.v1 WebSocket protocol.
   * Selected files stay on the uploader's device; the host only requests chunks on demand.
   */
  function BrowserSourceClient(options) {
    options = options || {};
    this.onFilesChanged = options.onFilesChanged || function () {};
    this.onError = options.onError || function () {};
    this.ws = null;
    this.helloAcked = false;
    this.chunkBytes = 65536;
    this.windowSize = 8;
    this.nextClientId = 1;
    this.pending = [];
    this.registerMap = {};
    this.filesById = {};
    this.streamStates = {};
    this.abortedStreams = {};
    this.framePool = [];
    this.closedByUser = false;
    this.lastHiddenNoticeAt = 0;
  }

  BrowserSourceClient.prototype.fileCount = function () {
    return Object.keys(this.filesById).length;
  };

  BrowserSourceClient.prototype.listFiles = function () {
    var result = [];
    for (var id in this.filesById) {
      if (Object.prototype.hasOwnProperty.call(this.filesById, id)) {
        result.push({ fileId: this.filesById[id].fileId, name: this.filesById[id].name, size: this.filesById[id].size });
      }
    }
    return result;
  };

  BrowserSourceClient.prototype.connect = function () {
    if (this.ws && (this.ws.readyState === 0 || this.ws.readyState === 1)) return;
    var self = this;
    var scheme = global.location.protocol === "https:" ? "wss://" : "ws://";
    var ws = new WebSocket(scheme + global.location.host + "/api/v1/browser-source");
    ws.binaryType = "arraybuffer";
    this.ws = ws;
    this.closedByUser = false;
    this.helloAcked = false;
    ws.onopen = function () {
      ws.send(JSON.stringify({ type: "hello", protocol: 1, client: "qingzhou-web" }));
    };
    ws.onmessage = function (event) {
      self.handleMessage(event.data);
    };
    ws.onerror = function () {
      // onclose performs the cleanup and user-visible notification.
    };
    ws.onclose = function () {
      var hadFiles = self.fileCount() > 0;
      var wasUserStop = self.closedByUser;
      self.ws = null;
      self.helloAcked = false;
      self.pending = [];
      self.registerMap = {};
      self.filesById = {};
      self.streamStates = {};
      self.abortedStreams = {};
      self.framePool = [];
      self.closedByUser = false;
      self.onFilesChanged();
      if (!wasUserStop && hadFiles) {
        self.onError("在线共享连接已断开，请重新选择文件共享；中途关闭页面会导致传输失败。");
      }
    };
  };

  BrowserSourceClient.prototype.addFiles = function (fileList) {
    var list = Array.prototype.slice.call(fileList || []);
    if (!list.length) return;
    this.connect();
    for (var i = 0; i < list.length; i++) {
      this.pending.push({ clientId: "c-" + (this.nextClientId++), file: list[i] });
    }
    if (this.helloAcked) this.sendRegister();
  };

  BrowserSourceClient.prototype.sendRegister = function () {
    if (!this.ws || this.ws.readyState !== 1 || !this.pending.length) return;
    var batch = this.pending.splice(0, this.pending.length);
    var self = this;
    var files = batch.map(function (item) {
      self.registerMap[item.clientId] = item.file;
      return {
        clientId: item.clientId,
        name: item.file.name,
        size: item.file.size,
        lastModified: item.file.lastModified || Date.now()
      };
    });
    this.ws.send(JSON.stringify({ type: "register", files: files }));
  };

  BrowserSourceClient.prototype.handleMessage = function (data) {
    if (typeof data !== "string") return;
    var msg;
    try { msg = JSON.parse(data); } catch (e) { return; }
    if (!msg || !msg.type) return;
    if (msg.type === "hello_ack") {
      this.helloAcked = true;
      this.chunkBytes = msg.chunkBytes || 65536;
      var negotiatedWindow = Number(msg.window);
      this.windowSize = isFinite(negotiatedWindow) && negotiatedWindow >= 1
        ? Math.min(Math.floor(negotiatedWindow), 16)
        : 8;
      this.sendRegister();
    } else if (msg.type === "registered") {
      var self = this;
      var files = msg.files || [];
      for (var i = 0; i < files.length; i++) {
        var file = files[i];
        var local = self.registerMap[file.clientId];
        if (!local) continue;
        delete self.registerMap[file.clientId];
        self.filesById[file.fileId] = {
          file: local,
          clientId: file.clientId,
          fileId: file.fileId,
          name: file.name,
          size: file.size
        };
      }
      var errors = msg.errors || [];
      if (errors.length) this.onError("部分文件无法共享：" + (errors[0].message || "文件名无效"));
      this.sendRegister();
      this.onFilesChanged();
    } else if (msg.type === "read") {
      this.handleRead(msg);
    } else if (msg.type === "abort_stream") {
      this.abortedStreams[msg.streamId] = true;
      delete this.streamStates[msg.streamId];
    } else if (msg.type === "stream_complete") {
      delete this.streamStates[msg.streamId];
      delete this.abortedStreams[msg.streamId];
    }
  };

  BrowserSourceClient.prototype.handleRead = function (msg) {
    var streamId = msg.streamId;
    if (this.abortedStreams[streamId]) return;
    var entry = this.filesById[msg.fileId];
    if (!entry || !entry.file) {
      this.sendControl({ type: "stream_error", streamId: streamId, code: "UNKNOWN_FILE", message: "文件不可用" });
      return;
    }
    var file = entry.file;
    var offset = Number(msg.offset);
    var length = Number(msg.length);
    if (!isFinite(offset) || !isFinite(length) || offset < 0 || length <= 0 ||
        offset + length > file.size || offset + length !== Math.floor(offset + length)) {
      this.sendControl({ type: "stream_error", streamId: streamId, code: "FILE_CHANGED", message: "文件大小已变化" });
      return;
    }
    var state = this.streamStates[streamId];
    if (!state) {
      state = this.streamStates[streamId] = { items: [], active: 0, failed: false };
    }
    state.items.push({
      offset: offset,
      length: length,
      file: file,
      started: false,
      done: false,
      buffer: null,
      errorCode: null
    });
    this.pumpStreamReads(streamId, state);
  };

  /**
   * Start up to `windowSize` concurrent slice reads for one stream. Results are sent strictly in
   * request order by flushStreamReads, so the host's sequential offset check still holds while
   * browser file I/O is pipelined across multiple chunks.
   */
  BrowserSourceClient.prototype.pumpStreamReads = function (streamId, state) {
    var self = this;
    if (state.failed || this.abortedStreams[streamId]) return;
    var limit = Math.max(1, Math.min(this.windowSize || 8, 16));
    for (var i = 0; i < state.items.length && state.active < limit; i++) {
      var item = state.items[i];
      if (item.started) continue;
      item.started = true;
      state.active++;
      (function (current) {
        current.file.slice(current.offset, current.offset + current.length).arrayBuffer().then(function (buffer) {
          state.active--;
          if (self.streamStates[streamId] !== state || self.abortedStreams[streamId] || state.failed) return;
          if (buffer.byteLength !== current.length) {
            current.errorCode = "FILE_CHANGED";
          } else {
            current.buffer = buffer;
          }
          current.done = true;
          self.flushStreamReads(streamId, state);
          self.pumpStreamReads(streamId, state);
        }).catch(function () {
          state.active--;
          if (self.streamStates[streamId] !== state || self.abortedStreams[streamId] || state.failed) return;
          current.errorCode = "SOURCE_READ_FAILED";
          current.done = true;
          self.flushStreamReads(streamId, state);
          self.pumpStreamReads(streamId, state);
        });
      })(item);
    }
  };

  BrowserSourceClient.prototype.flushStreamReads = function (streamId, state) {
    if (state.failed || this.abortedStreams[streamId]) return;
    while (state.items.length > 0) {
      var item = state.items[0];
      if (!item.done) break;
      state.items.shift();
      if (item.errorCode) {
        state.failed = true;
        state.items.length = 0;
        this.sendControl({
          type: "stream_error",
          streamId: streamId,
          code: item.errorCode,
          message: item.errorCode === "FILE_CHANGED" ? "文件长度已变化" : "文件不可读"
        });
        return;
      }
      this.sendBinaryFrame(streamId, item.offset, item.buffer);
    }
    if (!state.items.length && state.active === 0 && !state.failed) {
      delete this.streamStates[streamId];
    }
  };

  BrowserSourceClient.prototype.acquireFrame = function (totalLength) {
    if (!this.framePool) this.framePool = [];
    for (var i = 0; i < this.framePool.length; i++) {
      if (this.framePool[i].bytes.length === totalLength) {
        return this.framePool.splice(i, 1)[0];
      }
    }
    var buffer = new ArrayBuffer(totalLength);
    return { buffer: buffer, bytes: new Uint8Array(buffer), view: new DataView(buffer) };
  };

  BrowserSourceClient.prototype.releaseFrame = function (entry) {
    if (!this.framePool) this.framePool = [];
    if (this.framePool.length < 8) this.framePool.push(entry);
  };

  BrowserSourceClient.prototype.sendBinaryFrame = function (streamId, offset, buffer) {
    if (!this.ws || this.ws.readyState !== 1) return;
    var total = 16 + buffer.byteLength;
    var entry = this.acquireFrame(total);
    var bytes = entry.bytes;
    var view = entry.view;
    view.setUint32(0, streamId, false);
    view.setUint8(4, 0);
    view.setUint8(5, 0);
    view.setUint8(6, 0);
    view.setUint8(7, 0);
    if (typeof view.setBigUint64 === "function" && typeof BigInt === "function") {
      view.setBigUint64(8, BigInt(offset), false);
    } else {
      var high = Math.floor(offset / 4294967296);
      var low = offset - high * 4294967296;
      view.setUint32(8, high, false);
      view.setUint32(12, low, false);
    }
    bytes.set(new Uint8Array(buffer), 16);
    try {
      this.ws.send(entry.buffer);
    } finally {
      this.releaseFrame(entry);
    }
  };

  BrowserSourceClient.prototype.sendControl = function (object) {
    if (!this.ws || this.ws.readyState !== 1) return;
    try { this.ws.send(JSON.stringify(object)); } catch (e) { /* connection closed */ }
  };

  BrowserSourceClient.prototype.stopAll = function () {
    var hadConnection = !!(this.ws && this.ws.readyState === 1);
    this.closedByUser = true;
    this.pending = [];
    this.registerMap = {};
    this.filesById = {};
    this.streamStates = {};
    this.abortedStreams = {};
    this.framePool = [];
    if (this.ws) {
      var ws = this.ws;
      this.ws = null;
      try { ws.close(1000, "stop sharing"); } catch (e) { /* ignore */ }
    }
    this.helloAcked = false;
    this.onFilesChanged();
    return hadConnection;
  };

  BrowserSourceClient.prototype.noteHidden = function () {
    if (this.fileCount() === 0) return false;
    var now = Date.now();
    if (now - this.lastHiddenNoticeAt < 8000) return false;
    this.lastHiddenNoticeAt = now;
    return true;
  };

  global.QingzhouBrowserSource = BrowserSourceClient;
})(window);
