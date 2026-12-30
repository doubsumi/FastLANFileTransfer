(function () {
  "use strict";

  var deviceNameEl = document.getElementById("deviceName");
  var deviceMetaEl = document.getElementById("deviceMeta");
  var onlinePill = document.getElementById("onlinePill");
  var lanPill = document.getElementById("lanPill");
  var fileCountEl = document.getElementById("fileCount");
  var fileListEl = document.getElementById("fileList");
  var stateLoading = document.getElementById("stateLoading");
  var stateError = document.getElementById("stateError");
  var stateEmpty = document.getElementById("stateEmpty");
  var errorTitleEl = document.getElementById("errorTitle");
  var errorTextEl = document.getElementById("errorText");
  var missingNote = document.getElementById("missingNote");
  var retryBtn = document.getElementById("retryBtn");
  var refreshBtn = document.getElementById("refreshBtn");
  var emptyRefreshBtn = document.getElementById("emptyRefreshBtn");
  var toastEl = document.getElementById("toast");

  var uploadBtn = document.getElementById("uploadBtn");
  var emptyUploadBtn = document.getElementById("emptyUploadBtn");
  var fileInput = document.getElementById("fileInput");
  var uploadPanel = document.getElementById("uploadPanel");
  var uploadTitleEl = document.getElementById("uploadTitle");
  var uploadMetaEl = document.getElementById("uploadMeta");
  var uploadCancelBtn = document.getElementById("uploadCancelBtn");

  var deviceListEl = document.getElementById("deviceList");
  var deviceCountEl = document.getElementById("deviceCount");
  var deviceModal = document.getElementById("deviceModal");
  var deviceModalScrim = document.getElementById("deviceModalScrim");
  var deviceModalClose = document.getElementById("deviceModalClose");
  var deviceModalTitle = document.getElementById("deviceModalTitle");
  var deviceModalMeta = document.getElementById("deviceModalMeta");
  var deviceModalState = document.getElementById("deviceModalState");
  var deviceModalStateTitle = document.getElementById("deviceModalStateTitle");
  var deviceModalStateText = document.getElementById("deviceModalStateText");
  var deviceFileList = document.getElementById("deviceFileList");

  var targetFileId = new URLSearchParams(window.location.search).get("fileId");
  var toastTimer = null;
  var loading = false;
  var hostDeviceName = "局域网设备";
  var activeDevice = null;
  var requesterId = "web-" + (window.crypto && window.crypto.randomUUID ? window.crypto.randomUUID() : String(Date.now()) + "-" + Math.random().toString(16).slice(2));
  var devRefreshTimer = null;

  function encodePath(id) {
    return encodeURIComponent(id);
  }

  function contentUrl(fileId) {
    return "/api/v1/public/files/" + encodePath(fileId) + "/content";
  }

  function downloadUrlOf(file) {
    return file.downloadUrl || contentUrl(file.fileId);
  }

  function formatSize(bytes) {
    if (bytes === null || bytes === undefined || bytes < 0) return "大小未知";
    if (bytes < 1024) return bytes + " B";
    var kb = bytes / 1024;
    if (kb < 1024) return kb.toFixed(1) + " KB";
    var mb = kb / 1024;
    if (mb < 1024) return mb.toFixed(1) + " MB";
    return (mb / 1024).toFixed(2) + " GB";
  }

  function formatDate(value) {
    if (!value) return "";
    var date = new Date(value);
    if (isNaN(date.getTime())) return "";
    try {
      return new Intl.DateTimeFormat("zh-CN", { year: "numeric", month: "2-digit", day: "2-digit" }).format(date);
    } catch (e) {
      return date.toLocaleDateString();
    }
  }

  function extensionOf(name) {
    var index = name.lastIndexOf(".");
    if (index <= 0 || index === name.length - 1) return "FILE";
    var ext = name.slice(index + 1).toUpperCase();
    return ext.length > 4 ? ext.slice(0, 4) : ext;
  }

  function kindOf(ext) {
    if (["JPG", "JPEG", "PNG", "GIF", "WEBP", "HEIC", "BMP"].indexOf(ext) >= 0) return "media";
    if (["MP4", "MOV", "MKV", "AVI", "WEBM", "MP3", "WAV", "FLAC", "M4A"].indexOf(ext) >= 0) return "media";
    if (["ZIP", "RAR", "7Z", "TAR", "GZ", "BZ2"].indexOf(ext) >= 0) return "archive";
    return "doc";
  }

  function showToast(text) {
    if (!toastEl) return;
    toastEl.textContent = text;
    toastEl.hidden = false;
    window.clearTimeout(toastTimer);
    toastTimer = window.setTimeout(function () {
      toastEl.hidden = true;
    }, 3200);
  }

  function setView(view) {
    stateLoading.hidden = view !== "loading";
    stateError.hidden = view !== "error";
    stateEmpty.hidden = view !== "empty";
    fileListEl.hidden = view !== "list";
    if (view !== "list") fileCountEl.hidden = true;
  }

  function showError(title, text) {
    errorTitleEl.textContent = title;
    errorTextEl.textContent = text;
    setView("error");
    onlinePill.hidden = true;
    lanPill.classList.add("pill-offline");
  }

  function showLoading() {
    if (!loading) setView("loading");
    refreshBtn.disabled = true;
  }

  function finishLoading() {
    loading = false;
    refreshBtn.disabled = false;
  }

  function clearChildren(node) {
    while (node.firstChild) node.removeChild(node.firstChild);
  }

  function buildFileCard(file, index) {
    var ext = extensionOf(file.name);
    var kind = kindOf(ext);
    var card = document.createElement("article");
    card.className = "file-card";
    card.dataset.fileId = file.fileId;
    if (targetFileId && file.fileId === targetFileId) card.classList.add("is-target");

    var badge = document.createElement("div");
    badge.className = "file-badge";
    badge.dataset.kind = kind;
    badge.setAttribute("aria-hidden", "true");
    badge.textContent = ext;

    var info = document.createElement("div");
    info.className = "file-info";

    var name = document.createElement("h3");
    name.className = "file-name";
    name.textContent = file.name;

    var meta = document.createElement("p");
    meta.className = "file-meta";
    var size = document.createElement("span");
    size.textContent = formatSize(file.size);
    meta.appendChild(size);
    if (file.deviceName) {
      var ownerSep = document.createElement("span");
      ownerSep.className = "sep";
      ownerSep.textContent = "·";
      meta.appendChild(ownerSep);
      var owner = document.createElement("span");
      owner.textContent = file.deviceName;
      meta.appendChild(owner);
    }
    if (file.onlineSource) {
      var onlineSep = document.createElement("span");
      onlineSep.className = "sep";
      onlineSep.textContent = "·";
      meta.appendChild(onlineSep);
      var onlineLabel = document.createElement("span");
      onlineLabel.textContent = "浏览器在线源";
      meta.appendChild(onlineLabel);
    }
    var modified = formatDate(file.modifiedAt);
    if (modified) {
      var sep = document.createElement("span");
      sep.className = "sep";
      sep.textContent = "·";
      meta.appendChild(sep);
      var date = document.createElement("span");
      date.textContent = modified;
      meta.appendChild(date);
    }

    info.appendChild(name);
    info.appendChild(meta);

    var link = document.createElement("a");
    link.className = "file-download";
    link.href = downloadUrlOf(file);
    link.setAttribute("download", "");
    link.setAttribute("role", "button");
    link.setAttribute("aria-label", "下载 " + file.name);
    link.innerHTML =
      '<svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' +
      '<path d="M12 4v10"></path><path d="M8 10.5l4 4 4-4"></path><path d="M5 19.5h14"></path></svg><span>下载</span>';
    link.addEventListener("click", function (event) {
      handleDownloadClick(event, file, link);
    });

    card.appendChild(badge);
    card.appendChild(info);
    card.appendChild(link);
    card.style.animationDelay = Math.min(index, 8) * 28 + "ms";
    return card;
  }

  function handleDownloadClick(event, file, link) {
    if (!window.fetch || !window.URL) return; // fall back to native anchor navigation
    event.preventDefault();
    if (link.getAttribute("aria-busy") === "true") return;
    link.setAttribute("aria-busy", "true");
    // Preflight: fetch resolves once response headers arrive, so an unavailable file is reported
    // as a friendly toast while the actual download still streams natively through the browser.
    var url = downloadUrlOf(file);
    fetch(url, { cache: "no-store", method: "GET" })
      .then(function (response) {
        if (response.ok && (response.headers.get("content-type") || "").indexOf("application/octet-stream") === 0) {
          if (response.body && response.body.cancel) response.body.cancel();
          var anchor = document.createElement("a");
          anchor.href = url;
          anchor.download = file.name;
          document.body.appendChild(anchor);
          anchor.click();
          anchor.remove();
        } else {
          return response.json().catch(function () { return null; }).then(function (payload) {
            var message = payload && payload.error && payload.error.message;
            if (response.status === 404) showToast(message || "文件不可用，可能已被移除或设为私有");
            else showToast(message || "下载失败，请稍后重试");
            if (response.status === 404 || response.status === 403) refreshFiles(false);
          });
        }
      })
      .catch(function () {
        showToast("网络中断，请确认设备仍在线后重试");
      })
      .then(function () {
        link.removeAttribute("aria-busy");
      });
  }

  function renderFiles(files) {
    clearChildren(fileListEl);
    var targetFound = false;
    files.forEach(function (file, index) {
      if (targetFileId && file.fileId === targetFileId) targetFound = true;
      fileListEl.appendChild(buildFileCard(file, index));
    });

    if (!files.length) {
      fileCountEl.hidden = true;
      missingNote.hidden = true;
      setView("empty");
      return;
    }

    fileCountEl.textContent = String(files.length);
    fileCountEl.hidden = false;
    setView("list");
    missingNote.hidden = !(targetFileId && !targetFound);
    if (targetFound) {
      var target = fileListEl.querySelector(".is-target");
      if (target && target.scrollIntoView) {
        window.setTimeout(function () {
          target.scrollIntoView({ behavior: "smooth", block: "center" });
        }, 120);
      }
    }
  }

  function fetchJson(path) {
    return fetch(path, { cache: "no-store" }).then(function (response) {
      if (!response.ok) {
        return response.json().catch(function () { return null; }).then(function (payload) {
          var message = payload && payload.error && payload.error.message;
          throw new Error(message || "请求失败（" + response.status + "）");
        });
      }
      return response.json();
    });
  }

  function newRequestId() {
    if (window.crypto && window.crypto.randomUUID) return window.crypto.randomUUID();
    return String(Date.now()) + "-" + Math.random().toString(16).slice(2) + "-" + Math.random().toString(16).slice(2);
  }

  function devicePlatformLabel(platform) {
    return platform === "windows" ? "Windows 电脑" : platform === "android" ? "Android 设备" : "局域网设备";
  }

  function renderDevices(devices) {
    if (!deviceListEl) return;
    clearChildren(deviceListEl);
    if (!devices || !devices.length) {
      var empty = document.createElement("p");
      empty.className = "section-hint";
      empty.textContent = "暂未发现其他在线设备。";
      deviceListEl.appendChild(empty);
      if (deviceCountEl) deviceCountEl.hidden = true;
      return;
    }
    devices.forEach(function (device) {
      var card = document.createElement("button");
      card.type = "button";
      card.className = "device-card-mini";
      var icon = document.createElement("span");
      icon.className = "device-card-icon";
      icon.textContent = device.platform === "windows" ? "PC" : "APP";
      var copy = document.createElement("span");
      copy.className = "device-card-copy";
      var name = document.createElement("h3");
      name.className = "device-card-name";
      name.textContent = device.deviceName || "设备";
      var meta = document.createElement("p");
      meta.className = "device-card-meta";
      meta.textContent = devicePlatformLabel(device.platform) + (device.local ? " · 本机" : " · 附近在线") + " · 点击查看";
      copy.appendChild(name);
      copy.appendChild(meta);
      card.appendChild(icon);
      card.appendChild(copy);
      card.addEventListener("click", function () { openDeviceModal(device); });
      deviceListEl.appendChild(card);
    });
    if (deviceCountEl) {
      deviceCountEl.textContent = String(devices.length);
      deviceCountEl.hidden = false;
    }
  }

  function refreshDevices() {
    if (!window.fetch) return Promise.resolve();
    return fetchJson("/api/v1/web/devices").then(function (envelope) {
      renderDevices(Array.isArray(envelope.devices) ? envelope.devices : []);
    }).catch(function () { /* keep the last device list when the host is briefly busy */ });
  }

  function renderDeviceModalState(title, text) {
    if (!deviceModalState) return;
    deviceModalState.hidden = false;
    if (deviceFileList) deviceFileList.hidden = true;
    if (deviceModalStateTitle) deviceModalStateTitle.textContent = title;
    if (deviceModalStateText) deviceModalStateText.textContent = text || "";
  }

  function closeDeviceModal() {
    if (!deviceModal) return;
    deviceModal.hidden = true;
    activeDevice = null;
    if (deviceFileList) clearChildren(deviceFileList);
  }

  function openDeviceModal(device) {
    if (!deviceModal) return;
    activeDevice = device;
    if (deviceModalTitle) deviceModalTitle.textContent = device.deviceName || "设备";
    if (deviceModalMeta) {
      deviceModalMeta.textContent = devicePlatformLabel(device.platform) + (device.local ? " · 本机设备" : " · 附近在线设备");
    }
    deviceModal.hidden = false;
    renderDeviceModalState("正在获取文件列表…", "请稍候");
    fetchJson((device.baseUrl || "") + "/api/v1/files").then(function (envelope) {
      if (!activeDevice || activeDevice.deviceId !== device.deviceId) return;
      renderDeviceFiles(device, Array.isArray(envelope.files) ? envelope.files : []);
    }).catch(function (error) {
      if (!activeDevice || activeDevice.deviceId !== device.deviceId) return;
      renderDeviceModalState("无法获取文件列表", error && error.message ? error.message : "请确认对方设备仍在线");
    });
  }

  function renderDeviceFiles(device, files) {
    if (!deviceFileList) return;
    clearChildren(deviceFileList);
    if (!files.length) {
      renderDeviceModalState("对方暂未发布文件", "对方添加文件后，刷新即可查看。");
      return;
    }
    if (deviceModalState) deviceModalState.hidden = true;
    deviceFileList.hidden = false;
    files.forEach(function (file, index) {
      var isPrivate = file.visibility === "private";
      var ext = extensionOf(file.name);
      var kind = kindOf(ext);
      var card = document.createElement("article");
      card.className = "file-card";

      var badge = document.createElement("div");
      badge.className = "file-badge";
      badge.dataset.kind = kind;
      badge.setAttribute("aria-hidden", "true");
      badge.textContent = ext;

      var info = document.createElement("div");
      info.className = "file-info";
      var name = document.createElement("h3");
      name.className = "file-name";
      name.textContent = file.name;
      var meta = document.createElement("p");
      meta.className = "file-meta";
      var size = document.createElement("span");
      size.textContent = formatSize(file.size);
      meta.appendChild(size);
      if (isPrivate) {
        var sep = document.createElement("span");
        sep.className = "sep";
        sep.textContent = "·";
        meta.appendChild(sep);
        var lock = document.createElement("span");
        lock.textContent = "私有 · 需对方同意";
        meta.appendChild(lock);
      }
      var modified = formatDate(file.modifiedAt);
      if (modified) {
        var dateSep = document.createElement("span");
        dateSep.className = "sep";
        dateSep.textContent = "·";
        meta.appendChild(dateSep);
        var date = document.createElement("span");
        date.textContent = modified;
        meta.appendChild(date);
      }
      info.appendChild(name);
      info.appendChild(meta);

      if (isPrivate) {
        var requestBtn = document.createElement("button");
        requestBtn.type = "button";
        requestBtn.className = "file-download file-request";
        requestBtn.textContent = "申请下载";
        requestBtn.addEventListener("click", function () {
          requestPrivateDownload(device, file, requestBtn);
        });
        card.appendChild(badge);
        card.appendChild(info);
        card.appendChild(requestBtn);
      } else {
        var link = document.createElement("a");
        link.className = "file-download";
        link.href = (device.baseUrl || "") + "/api/v1/public/files/" + encodePath(file.fileId) + "/content";
        link.setAttribute("download", "");
        link.setAttribute("role", "button");
        link.setAttribute("aria-label", "下载 " + file.name);
        link.innerHTML =
          '<svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' +
          '<path d="M12 4v10"></path><path d="M8 10.5l4 4 4-4"></path><path d="M5 19.5h14"></path></svg><span>下载</span>';
        card.appendChild(badge);
        card.appendChild(info);
        card.appendChild(link);
      }
      card.style.animationDelay = Math.min(index, 8) * 28 + "ms";
      deviceFileList.appendChild(card);
    });
  }

  function resetRequestButton(button, text) {
    if (!button) return;
    button.disabled = false;
    button.dataset.busy = "0";
    button.textContent = text;
  }

  function triggerBrowserDownload(url, name) {
    var anchor = document.createElement("a");
    anchor.href = url;
    anchor.download = name || "";
    document.body.appendChild(anchor);
    anchor.click();
    anchor.remove();
  }

  function pollPrivateDownload(device, file, button, requestId, attempts) {
    fetch((device.baseUrl || "") + "/api/v1/download-requests/" + encodePath(requestId), { cache: "no-store" })
      .then(function (response) {
        if (response.status === 404) return { status: "expired" };
        if (!response.ok) {
          return response.json().catch(function () { return null; }).then(function (payload) {
            throw new Error((payload && payload.error && payload.error.message) || "下载申请状态查询失败");
          });
        }
        return response.json();
      })
      .then(function (status) {
        if (status.status === "approved" && status.inviteToken) {
          resetRequestButton(button, "申请下载");
          showToast("对方已同意，开始下载「" + file.name + "」");
          triggerBrowserDownload(
            (device.baseUrl || "") + "/api/v1/files/" + encodePath(file.fileId) + "/content?invite=" +
              encodeURIComponent(status.inviteToken) + "&plain=1",
            file.name
          );
          return;
        }
        if (status.status === "rejected") {
          resetRequestButton(button, "申请下载");
          showToast("对方拒绝了「" + file.name + "」的下载申请");
          return;
        }
        if (status.status === "expired" || attempts >= 80) {
          resetRequestButton(button, "申请下载");
          showToast("下载申请已过期，对方未响应");
          return;
        }
        window.setTimeout(function () {
          pollPrivateDownload(device, file, button, requestId, attempts + 1);
        }, 1000);
      })
      .catch(function (error) {
        resetRequestButton(button, "申请下载");
        showToast(error && error.message ? error.message : "下载申请状态查询失败，请重试");
      });
  }

  function requestPrivateDownload(device, file, button) {
    if (!button || button.dataset.busy === "1") return;
    button.dataset.busy = "1";
    button.disabled = true;
    button.textContent = "申请中…";
    var requestId = newRequestId();
    fetch((device.baseUrl || "") + "/api/v1/download-requests", {
      method: "POST",
      cache: "no-store",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        requestId: requestId,
        requesterDeviceId: requesterId,
        requesterDeviceName: "浏览器 · " + hostDeviceName,
        fileId: file.fileId
      })
    }).then(function (response) {
      if (!response.ok) {
        return response.json().catch(function () { return null; }).then(function (payload) {
          throw new Error((payload && payload.error && payload.error.message) || "下载申请发送失败");
        });
      }
      button.textContent = "等待对方同意…";
      showToast("已向「" + (device.deviceName || "对方设备") + "」发送下载申请，等待对方同意");
      pollPrivateDownload(device, file, button, requestId, 0);
    }).catch(function (error) {
      resetRequestButton(button, "申请下载");
      showToast(error && error.message ? error.message : "下载申请发送失败，对方可能已离线");
    });
  }

  function refreshFiles(showLoadingState) {
    if (loading) return Promise.resolve();
    loading = true;
    if (showLoadingState !== false) setView("loading");
    refreshBtn.disabled = true;
    missingNote.hidden = true;
    return Promise.all([
      fetchJson("/api/v1/device"),
      fetchJson("/api/v1/web/files"),
      fetchJson("/api/v1/web/devices").catch(function () { return { devices: [] }; })
    ]).then(function (results) {
      var device = results[0];
      var fileEnvelope = results[1];
      var deviceEnvelope = results[2];
      if (device && device.deviceName) {
        hostDeviceName = device.deviceName;
        deviceNameEl.textContent = device.deviceName;
        var platform = device.platform === "windows" ? "Windows 电脑" : device.platform === "android" ? "Android 设备" : "局域网设备";
        deviceMetaEl.textContent = platform + " · 汇总本机与附近在线设备的公开文件，无需安装应用";
      }
      onlinePill.hidden = false;
      lanPill.classList.remove("pill-offline");
      renderDevices(Array.isArray(deviceEnvelope.devices) ? deviceEnvelope.devices : []);
      renderFiles(Array.isArray(fileEnvelope.files) ? fileEnvelope.files : []);
      finishLoading();
    }).catch(function (error) {
      var offline = error && error.name === "TypeError";
      showError(
        offline ? "无法连接到这台设备" : "公共频道暂时不可用",
        offline
          ? "请确认设备上的轻舟仍在运行，并且你与它连接在同一个 Wi-Fi 或局域网。"
          : (error && error.message ? error.message : "请稍后重试。")
      );
      finishLoading();
    });
  }

  // -------------------------------------------------------------------------------------------
  // Online sharing: files stay on the uploader's device; the host only relays chunks on demand.
  // -------------------------------------------------------------------------------------------
  var sourceClient = null;
  if (window.QingzhouBrowserSource) {
    sourceClient = new window.QingzhouBrowserSource({
      onFilesChanged: function () {
        var count = sourceClient ? sourceClient.fileCount() : 0;
        if (count > 0) {
          if (uploadPanel) uploadPanel.hidden = false;
          if (uploadTitleEl) uploadTitleEl.textContent = "在线共享中（" + count + " 个文件）";
          if (uploadMetaEl) uploadMetaEl.textContent = "文件不会保存到主机；请保持本页面打开，直到接收方下载完成。";
        } else if (uploadPanel) {
          uploadPanel.hidden = true;
        }
        refreshFiles(false);
      },
      onError: function (text) {
        showToast(text);
      }
    });
  }

  function pickFiles() {
    if (!sourceClient) {
      showToast("当前页面脚本未加载完整，请刷新页面后重试");
      return;
    }
    if (!fileInput) return;
    fileInput.value = "";
    fileInput.click();
  }

  if (fileInput) {
    fileInput.addEventListener("change", function () {
      if (!fileInput.files || fileInput.files.length === 0) return;
      if (!sourceClient) {
        showToast("当前浏览器不支持在线共享，请更换现代浏览器");
        return;
      }
      sourceClient.addFiles(fileInput.files);
      fileInput.value = "";
    });
  }
  if (uploadBtn) uploadBtn.addEventListener("click", pickFiles);
  if (emptyUploadBtn) emptyUploadBtn.addEventListener("click", pickFiles);
  if (uploadCancelBtn) {
    uploadCancelBtn.addEventListener("click", function () {
      if (!sourceClient) return;
      sourceClient.stopAll();
      showToast("已停止在线共享");
    });
  }

  // Closing or leaving the page while files are still being shared aborts transfers.
  window.addEventListener("beforeunload", function (event) {
    if (sourceClient && sourceClient.fileCount() > 0) {
      event.preventDefault();
      event.returnValue = "";
      return "";
    }
  });
  window.addEventListener("pagehide", function () {
    if (sourceClient && sourceClient.fileCount() > 0) sourceClient.stopAll();
  });
  document.addEventListener("visibilitychange", function () {
    if (document.visibilityState === "hidden" && sourceClient && sourceClient.noteHidden()) {
      showToast("请保持此页面打开：关闭或后台挂起页面会导致传输失败");
    }
  });

  if (deviceModalClose) deviceModalClose.addEventListener("click", closeDeviceModal);
  if (deviceModalScrim) deviceModalScrim.addEventListener("click", closeDeviceModal);
  document.addEventListener("keydown", function (event) {
    if (event.key === "Escape" && deviceModal && !deviceModal.hidden) closeDeviceModal();
  });
  devRefreshTimer = window.setInterval(function () {
    if (deviceModal && !deviceModal.hidden) return;
    refreshDevices();
  }, 4000);

  retryBtn.addEventListener("click", function () { refreshFiles(true); });
  refreshBtn.addEventListener("click", function () { refreshFiles(false); });
  emptyRefreshBtn.addEventListener("click", function () { refreshFiles(false); });

  if (!window.fetch) {
    showError("浏览器版本过旧", "当前浏览器不支持网络请求，请使用较新的 Chrome、Safari 或 Edge 浏览器访问。");
    document.body.classList.add("no-fetch");
    if (uploadBtn) uploadBtn.disabled = true;
    if (emptyUploadBtn) emptyUploadBtn.disabled = true;
    return;
  }

  refreshFiles(true);
})();
