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
  var uploadProgressTrack = document.getElementById("uploadProgressTrack");
  var uploadProgressFill = document.getElementById("uploadProgressFill");
  var uploadCancelBtn = document.getElementById("uploadCancelBtn");

  var targetFileId = new URLSearchParams(window.location.search).get("fileId");
  var toastTimer = null;
  var loading = false;

  // Upload queue state (sequential uploads, raw binary stream per file)
  var uploadActive = false;
  var uploadCancelled = false;
  var uploadQueue = [];
  var uploadTotal = 0;
  var uploadIndex = 0;
  var uploadSuccessCount = 0;
  var uploadFailureCount = 0;
  var uploadLastError = "";
  var uploadLastUploadedId = null;
  var activeXhr = null;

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
    refreshBtn.disabled = uploadActive;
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

  function refreshFiles(showLoadingState) {
    if (loading) return Promise.resolve();
    loading = true;
    if (showLoadingState !== false) setView("loading");
    refreshBtn.disabled = true;
    missingNote.hidden = true;
    return Promise.all([
      fetchJson("/api/v1/device"),
      fetchJson("/api/v1/web/files")
    ]).then(function (results) {
      var device = results[0];
      var fileEnvelope = results[1];
      if (device && device.deviceName) {
        deviceNameEl.textContent = device.deviceName;
        var platform = device.platform === "windows" ? "Windows 电脑" : device.platform === "android" ? "Android 设备" : "局域网设备";
        deviceMetaEl.textContent = platform + " · 汇总本机与附近在线设备的公开文件，无需安装应用";
      }
      onlinePill.hidden = false;
      lanPill.classList.remove("pill-offline");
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
  // Upload: every visitor can share files to the public channel; POST /api/v1/public/files
  // -------------------------------------------------------------------------------------------

  function setUploadControlsDisabled(disabled) {
    if (uploadBtn) uploadBtn.disabled = disabled;
    if (emptyUploadBtn) emptyUploadBtn.disabled = disabled;
    refreshBtn.disabled = disabled || loading;
  }

  function updateUploadProgress(title, meta, fraction) {
    if (uploadTitleEl) uploadTitleEl.textContent = title;
    if (uploadMetaEl) uploadMetaEl.textContent = meta;
    var percent = Math.max(0, Math.min(100, Math.round((fraction || 0) * 100)));
    if (uploadProgressFill) uploadProgressFill.style.width = percent + "%";
    if (uploadProgressTrack) uploadProgressTrack.setAttribute("aria-valuenow", String(percent));
  }

  function pickFiles() {
    if (uploadActive || !fileInput) return;
    fileInput.value = "";
    fileInput.click();
  }

  function parseJsonSafe(text) {
    try {
      return text ? JSON.parse(text) : null;
    } catch (e) {
      return null;
    }
  }

  function errorMessageFrom(xhr) {
    var payload = parseJsonSafe(xhr.responseText);
    if (payload && payload.error && payload.error.message) return payload.error.message;
    if (xhr.status === 429) return "请求过于频繁，请稍后重试";
    if (xhr.status === 415) return "当前浏览器或文件类型不受支持";
    if (xhr.status === 403) return "仅允许同一局域网设备访问";
    if (xhr.status === 503) return "设备暂时不可用，请稍后重试";
    if (xhr.status === 507) return "设备存储空间不足，无法保存文件";
    return "上传失败，请稍后重试";
  }

  function startUpload(files) {
    if (uploadActive || !files.length) return;
    uploadActive = true;
    uploadCancelled = false;
    uploadQueue = files.slice();
    uploadTotal = uploadQueue.length;
    uploadIndex = 0;
    uploadSuccessCount = 0;
    uploadFailureCount = 0;
    uploadLastError = "";
    uploadLastUploadedId = null;
    if (uploadPanel) uploadPanel.hidden = false;
    setUploadControlsDisabled(true);
    uploadNext();
  }

  function uploadNext() {
    if (!uploadActive) return;
    if (uploadCancelled || uploadIndex >= uploadTotal) {
      finishUpload(uploadCancelled);
      return;
    }
    var file = uploadQueue[uploadIndex];
    var position = uploadIndex + 1;
    var baseTitle = uploadTotal > 1 ? "正在上传（" + position + "/" + uploadTotal + "）" : "正在上传";
    updateUploadProgress(baseTitle, file.name + " · 0%", 0);

    var xhr = new XMLHttpRequest();
    activeXhr = xhr;
    xhr.open("POST", "/api/v1/public/files", true);
    xhr.setRequestHeader("Content-Type", "application/octet-stream");
    xhr.setRequestHeader("X-File-Name", encodeURIComponent(file.name));

    xhr.upload.onprogress = function (event) {
      if (!uploadActive || activeXhr !== xhr) return;
      if (event.lengthComputable && event.total > 0) {
        var fraction = event.loaded / event.total;
        updateUploadProgress(baseTitle, file.name + " · " + Math.round(fraction * 100) + "%", fraction);
      }
    };

    xhr.onload = function () {
      if (activeXhr === xhr) activeXhr = null;
      if (!uploadActive) return;
      var payload = parseJsonSafe(xhr.responseText);
      if (xhr.status === 200 || xhr.status === 201) {
        uploadSuccessCount++;
        var uploaded = payload && payload.file;
        if (uploaded && uploaded.fileId) uploadLastUploadedId = uploaded.fileId;
        uploadIndex++;
        uploadNext();
      } else {
        uploadFailureCount++;
        uploadLastError = errorMessageFrom(xhr);
        uploadIndex++;
        uploadNext();
      }
    };

    xhr.onerror = function () {
      if (activeXhr === xhr) activeXhr = null;
      if (!uploadActive) return;
      uploadFailureCount++;
      uploadLastError = "网络中断，请确认设备仍在线后重试";
      uploadIndex++;
      uploadNext();
    };

    xhr.onabort = function () {
      if (activeXhr === xhr) activeXhr = null;
      if (!uploadActive) return;
      uploadCancelled = true;
      finishUpload(true);
    };

    xhr.send(file);
  }

  function finishUpload(cancelled) {
    if (!uploadActive) return;
    var uploadedCount = uploadSuccessCount;
    var failedCount = uploadFailureCount;
    var lastError = uploadLastError;
    var uploadedId = uploadLastUploadedId;
    uploadActive = false;
    uploadCancelled = false;
    activeXhr = null;
    uploadQueue = [];
    if (uploadPanel) uploadPanel.hidden = true;
    setUploadControlsDisabled(false);

    if (uploadedId) targetFileId = uploadedId;
    if (uploadedCount > 0) {
      var message;
      if (cancelled) {
        message = "已取消上传，已完成 " + uploadedCount + " 个文件";
      } else if (failedCount > 0) {
        message = "已上传 " + uploadedCount + " 个，另有 " + failedCount + " 个失败：" + lastError;
      } else if (uploadedCount === 1) {
        message = "文件已上传并公开到公共频道";
      } else {
        message = "已上传 " + uploadedCount + " 个文件并公开到公共频道";
      }
      showToast(message);
      refreshFiles(false);
    } else if (cancelled) {
      showToast("已取消上传");
    } else if (failedCount > 0) {
      showToast(lastError || "上传失败，请稍后重试");
    }
  }

  if (fileInput) {
    fileInput.addEventListener("change", function () {
      if (!fileInput.files || fileInput.files.length === 0) return;
      startUpload(Array.prototype.slice.call(fileInput.files));
    });
  }
  if (uploadBtn) uploadBtn.addEventListener("click", pickFiles);
  if (emptyUploadBtn) emptyUploadBtn.addEventListener("click", pickFiles);
  if (uploadCancelBtn) {
    uploadCancelBtn.addEventListener("click", function () {
      if (!uploadActive) return;
      uploadCancelled = true;
      if (activeXhr) {
        activeXhr.abort();
      } else {
        finishUpload(true);
      }
    });
  }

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
