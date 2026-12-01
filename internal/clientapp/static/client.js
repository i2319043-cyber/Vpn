(() => {
  let controlPlaneURL = "";
  let currentManifest = null;
  let selectedNode = null;
  let isConnected = false;
  let transportMode = "auto";
  let prevRx = 0;
  let prevTx = 0;
  const rxHist = new Array(32).fill(0);
  const txHist = new Array(32).fill(0);

  const $ = (id) => document.getElementById(id);

  function flagEmoji(cc) {
    if (!cc || cc.length !== 2) return "🌐";
    const u = cc.toUpperCase();
    return String.fromCodePoint(...[...u].map((c) => 127397 + c.charCodeAt(0)));
  }

  function formatBytes(bytes) {
    if (!bytes || bytes <= 0) return "0 B";
    const units = ["B", "KB", "MB", "GB"];
    const i = Math.min(Math.floor(Math.log(bytes) / Math.log(1024)), units.length - 1);
    return `${(bytes / Math.pow(1024, i)).toFixed(i === 0 ? 0 : 1)} ${units[i]}`;
  }

  function formatHMS(sec) {
    const h = String(Math.floor(sec / 3600)).padStart(2, "0");
    const m = String(Math.floor((sec % 3600) / 60)).padStart(2, "0");
    const s = String(sec % 60).padStart(2, "0");
    return `${h}:${m}:${s}`;
  }

  async function appApi(path, opts = {}) {
    const res = await fetch(path, {
      headers: { "Content-Type": "application/json" },
      ...opts,
    });
    const data = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
    return data;
  }

  function switchTab(tabName) {
    document.querySelectorAll(".mob-tab").forEach((el) => el.classList.remove("active"));
    document.querySelectorAll(".mob-nav-btn").forEach((b) => b.classList.remove("active"));
    $(`mob-tab-${tabName}`).classList.add("active");
    document.querySelector(`.mob-nav-btn[data-mobtab="${tabName}"]`).classList.add("active");
  }

  document.querySelectorAll(".mob-nav-btn").forEach((btn) => {
    btn.addEventListener("click", () => switchTab(btn.dataset.mobtab));
  });

  $("selected-node-card").addEventListener("click", () => switchTab("locations"));

  // Segmented Transport Mode
  document.querySelectorAll(".seg-btn").forEach((btn) => {
    btn.addEventListener("click", async () => {
      document.querySelectorAll(".seg-btn").forEach((b) => b.classList.remove("active"));
      btn.classList.add("active");
      transportMode = btn.dataset.mode;
      $("power-sublabel").textContent =
        transportMode === "tls" ? "TLS 1.3 STEALTH" : transportMode === "udp" ? "UDP TURBO" : "AUTO DUAL-CORE";
      if (isConnected) await connectSelectedNode();
    });
  });

  function drawSparkline() {
    const canvas = $("sparkline-canvas");
    if (!canvas) return;
    const ctx = canvas.getContext("2d");
    const w = canvas.width;
    const h = canvas.height;
    ctx.clearRect(0, 0, w, h);

    ctx.strokeStyle = "rgba(148, 163, 184, 0.12)";
    ctx.lineWidth = 1;
    [h * 0.35, h * 0.7].forEach((y) => {
      ctx.beginPath();
      ctx.moveTo(0, y);
      ctx.lineTo(w, y);
      ctx.stroke();
    });

    const maxVal = Math.max(512, ...rxHist, ...txHist) * 1.15;
    const plot = (arr, stroke, fill) => {
      const step = w / (arr.length - 1);
      ctx.beginPath();
      arr.forEach((v, i) => {
        const x = i * step;
        const y = h - 4 - (v / maxVal) * (h - 10);
        if (i === 0) ctx.moveTo(x, y);
        else ctx.lineTo(x, y);
      });
      ctx.strokeStyle = stroke;
      ctx.lineWidth = 2;
      ctx.stroke();
      ctx.lineTo(w, h);
      ctx.lineTo(0, h);
      ctx.closePath();
      ctx.fillStyle = fill;
      ctx.fill();
    };

    plot(rxHist, "#34d399", "rgba(52, 211, 153, 0.2)");
    plot(txHist, "#22d3ee", "rgba(34, 211, 238, 0.15)");
  }

  function renderNodes() {
    if (selectedNode) {
      $("cur-node-flag").textContent = flagEmoji(selectedNode.country_code);
      $("cur-node-name").textContent = selectedNode.name;
      $("cur-node-meta").textContent = `${selectedNode.region} · Нагрузка ${selectedNode.load_percent}% · ${selectedNode.latency_ms} ms`;
    }

    const box = $("nodes-list");
    const nodes = (currentManifest && currentManifest.nodes) || [];
    $("nav-loc-label").textContent = nodes.length ? `Локации (${nodes.length})` : "Локации";

    box.innerHTML = nodes
      .map((n) => {
        const sel = selectedNode && selectedNode.id === n.id ? "selected" : "";
        return `
          <div class="node-card ${sel}" data-node-id="${n.id}">
            <div class="node-left">
              <span class="node-flag">${flagEmoji(n.country_code)}</span>
              <div>
                <div class="node-title">${n.name}</div>
                <div class="node-sub">${n.region} · Загрузка ${n.load_percent}%</div>
              </div>
            </div>
            <div class="node-ping">${n.latency_ms} ms</div>
          </div>`;
      })
      .join("");

    box.querySelectorAll(".node-card").forEach((el) => {
      el.addEventListener("click", async () => {
        const picked = nodes.find((x) => x.id === el.dataset.nodeId);
        if (!picked) return;
        selectedNode = picked;
        renderNodes();
        switchTab("tunnel");
        if (isConnected) await connectSelectedNode();
      });
    });
  }

  async function loadSubscription(token) {
    const manifest = await appApi("/api/app/subscription", {
      method: "POST",
      body: JSON.stringify({ control_plane_url: controlPlaneURL, token }),
    });
    currentManifest = manifest;
    $("prof-name").textContent = manifest.user_name;
    $("prof-vip").textContent = `Туннельный IP: ${manifest.assigned_ip}`;
    selectedNode =
      manifest.nodes.find((n) => n.id === manifest.recommended_node_id) || manifest.nodes[0] || null;
    renderNodes();
    localStorage.setItem("astra_sub_token", token);
  }

  async function connectSelectedNode() {
    if (!selectedNode) {
      switchTab("profile");
      return;
    }
    $("power-label").textContent = "СВЯЗЬ...";
    const splitApps = Array.from(document.querySelectorAll(".split-cb:checked")).map((el) => el.value);
    const killSwitch = $("kill-switch-cb").checked;
    try {
      await appApi("/api/app/connect", {
        method: "POST",
        body: JSON.stringify({
          astra_uri: selectedNode.astra_uri,
          node_name: selectedNode.name,
          region: selectedNode.region,
          country_code: selectedNode.country_code,
          transport_mode: transportMode,
          kill_switch: killSwitch,
          split_apps: splitApps,
        }),
      });
      await pollStatus();
    } catch (err) {
      alert(`Ошибка подключения: ${err.message}`);
      await pollStatus();
    }
  }

  $("power-btn").addEventListener("click", async () => {
    if (isConnected) {
      await appApi("/api/app/disconnect", { method: "POST" });
      await pollStatus();
    } else {
      await connectSelectedNode();
    }
  });

  $("ping-burst-btn").addEventListener("click", async () => {
    await appApi("/api/app/ping", { method: "POST" }).catch(() => {});
    await pollStatus();
  });

  function syncSplitBadge() {
    const cnt = document.querySelectorAll(".split-cb:checked").length;
    $("banks-count").textContent = cnt;
    $("prof-split-count").textContent = `${cnt} прил. ›`;
  }
  syncSplitBadge();

  $("open-banks-btn").addEventListener("click", () => $("split-drawer").classList.remove("hidden"));
  $("prof-open-split").addEventListener("click", () => $("split-drawer").classList.remove("hidden"));
  $("close-split-btn").addEventListener("click", () => $("split-drawer").classList.add("hidden"));
  $("save-split-btn").addEventListener("click", async () => {
    syncSplitBadge();
    $("split-drawer").classList.add("hidden");
    if (isConnected) await connectSelectedNode();
  });

  $("sub-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    $("sub-error").classList.add("hidden");
    try {
      await loadSubscription($("sub-token-input").value.trim());
      switchTab("tunnel");
    } catch (err) {
      $("sub-error").textContent = err.message;
      $("sub-error").classList.remove("hidden");
    }
  });

  async function pollStatus() {
    try {
      const st = await appApi("/api/app/status");
      isConnected = !!st.connected;
      const orbWrap = document.querySelector(".orb-wrap");

      if (isConnected) {
        const proto = (st.transport || "udp").toUpperCase();
        const curRx = st.rx_bytes || 0;
        const curTx = st.tx_bytes || 0;
        const dRx = Math.max(0, curRx - prevRx);
        const dTx = Math.max(0, curTx - prevTx);
        prevRx = curRx;
        prevTx = curTx;

        rxHist.shift(); rxHist.push(dRx);
        txHist.shift(); txHist.push(dTx);

        $("brand-icon").classList.add("connected");
        $("proto-chip").textContent = proto;
        $("proto-chip").classList.add("connected");
        $("sub-user-badge").textContent = "Шифрование X25519 + AES-256-GCM активно";
        $("conn-timer").textContent = formatHMS(st.uptime_seconds || 0);
        $("conn-timer").classList.add("connected");
        $("conn-vip").textContent = `VIP · ${st.assigned_ip} (${proto === "TLS" ? "TLS 1.3 Anti-DPI" : "UDP Turbo"})`;

        orbWrap.classList.add("connected");
        $("power-btn").classList.add("connected");
        $("power-label").textContent = "ЗАЩИЩЕНО";
        $("vpn-key-badge").classList.remove("hidden");
        $("ping-burst-btn").classList.remove("hidden");

        $("tel-rx-speed").textContent = `${formatBytes(dRx)}/s`;
        $("tel-tx-speed").textContent = `${formatBytes(dTx)}/s`;
        $("tel-rx-total").textContent = `Всего: ${formatBytes(curRx)}`;
        $("tel-tx-total").textContent = `Всего: ${formatBytes(curTx)}`;
      } else {
        prevRx = 0; prevTx = 0;
        rxHist.fill(0); txHist.fill(0);
        $("brand-icon").classList.remove("connected");
        $("proto-chip").textContent = "PRO v2";
        $("proto-chip").classList.remove("connected");
        $("sub-user-badge").textContent = "Защита трафика отключена";
        $("conn-timer").textContent = "00:00:00";
        $("conn-timer").classList.remove("connected");
        $("conn-vip").textContent = "Нажмите сферу для мгновенной защиты";
        orbWrap.classList.remove("connected");
        $("power-btn").classList.remove("connected");
        $("power-label").textContent = "ПУСК";
        $("vpn-key-badge").classList.add("hidden");
        $("ping-burst-btn").classList.add("hidden");
        $("tel-rx-speed").textContent = "0 B/s";
        $("tel-tx-speed").textContent = "0 B/s";
      }
      drawSparkline();
    } catch {
      // ignore transient error
    }
  }

  function playBootSplash() {
    const splash = $("boot-splash");
    const bar = $("splash-prog-bar");
    const stage = $("splash-stage-text");
    if (!splash) return;
    splash.classList.remove("hidden", "fade-out");
    bar.style.width = "10%";
    stage.textContent = "ИНИЦИАЛИЗАЦИЯ ЯДРА GO...";

    setTimeout(() => {
      bar.style.width = "45%";
      stage.textContent = "ПРОВЕРКА КРИПТОГРАФИИ X25519 + AES-256-GCM...";
    }, 360);
    setTimeout(() => {
      bar.style.width = "82%";
      stage.textContent = "ГОТОВНОСТЬ DUAL-TRANSPORT (UDP / TLS 1.3)...";
    }, 900);
    setTimeout(() => {
      bar.style.width = "100%";
      stage.textContent = "ЗАЩИЩЁННАЯ СРЕДА АКТИВНА";
    }, 1350);
    setTimeout(() => {
      splash.classList.add("fade-out");
      setTimeout(() => splash.classList.add("hidden"), 540);
    }, 1780);
  }

  if ($("replay-splash-btn")) {
    $("replay-splash-btn").addEventListener("click", playBootSplash);
  }

  async function init() {
    playBootSplash();
    drawSparkline();
    try {
      const boot = await appApi("/api/app/bootstrap");
      controlPlaneURL = boot.default_control_plane || "";
      const savedToken = localStorage.getItem("astra_sub_token") || boot.demo_sub_token || "";
      if (savedToken) {
        $("sub-token-input").value = savedToken;
        await loadSubscription(savedToken).catch(() => {});
      }
    } catch {}
    await pollStatus();
    setInterval(pollStatus, 1000);
  }

  init();
})();
