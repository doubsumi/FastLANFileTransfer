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
    this.nextClientId = 1;
    this.pending = [];
    this.registerMap = {};
    this.filesById = {};
    this.streamQueues = {};
    this.abortedStreams = {};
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
      self.streamQueues = {};
      self.abortedStreams = {};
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
      delete this.streamQueues[msg.streamId];
    } else if (msg.type === "stream_complete") {
      delete this.streamQueues[msg.streamId];
    }
  };

  BrowserSourceClient.prototype.handleRead = function (msg) {
    var self = this;
    var streamId = msg.streamId;
    var previous = this.streamQueues[streamId] || Promise.resolve();
    var task = previous.then(function () {
      if (self.abortedStreams[streamId]) return;
      var entry = self.filesById[msg.fileId];
      if (!entry || !entry.file) {
        self.sendControl({ type: "stream_error", streamId: streamId, code: "UNKNOWN_FILE", message: "文件不可用" });
        return;
      }
      var file = entry.file;
      var offset = Number(msg.offset);
      var length = Number(msg.length);
      if (!isFinite(offset) || !isFinite(length) || offset < 0 || length <= 0 ||
          offset + length > file.size || offset + length !== Math.floor(offset + length)) {
        self.sendControl({ type: "stream_error", streamId: streamId, code: "FILE_CHANGED", message: "文件大小已变化" });
        return;
      }
      return file.slice(offset, offset + length).arrayBuffer().then(function (buffer) {
        if (self.abortedStreams[streamId]) return;
        if (buffer.byteLength !== length) {
          self.sendControl({ type: "stream_error", streamId: streamId, code: "FILE_CHANGED", message: "文件长度已变化" });
          return;
        }
        self.sendBinaryFrame(streamId, offset, buffer);
      }).catch(function () {
        self.sendControl({ type: "stream_error", streamId: streamId, code: "SOURCE_READ_FAILED", message: "文件不可读" });
      });
    }).catch(function () {
      // Keep the per-stream queue alive for subsequent requests.
    });
    this.streamQueues[streamId] = task;
    task.then(function () {
      if (self.streamQueues[streamId] === task) delete self.streamQueues[streamId];
      delete self.abortedStreams[streamId];
    });
  };

  BrowserSourceClient.prototype.sendBinaryFrame = function (streamId, offset, buffer) {
    if (!this.ws || this.ws.readyState !== 1) return;
    var header = new ArrayBuffer(16);
    var view = new DataView(header);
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
    var frame = new Uint8Array(16 + buffer.byteLength);
    frame.set(new Uint8Array(header), 0);
    frame.set(new Uint8Array(buffer), 16);
    this.ws.send(frame.buffer);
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
    this.streamQueues = {};
    this.abortedStreams = {};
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
