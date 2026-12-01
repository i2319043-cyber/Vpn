(() => {
  let controlPlaneURL = "";
  let currentManifest = null;
  let selectedNode = null;
  let isConnected = false;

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

  function renderNodes() {
    const box = $("nodes-list");
    if (!currentManifest || !currentManifest.nodes || currentManifest.nodes.length === 0) {
      box.innerHTML = `<div class="empty-nodes">Нажмите «Ключ», чтобы активировать подписку <code>sub_...</code></div>`;
      return;
    }

    box.innerHTML = currentManifest.nodes
      .map((n) => {
        const sel = selectedNode && selectedNode.id === n.id ? "selected" : "";
        return `
          <div class="node-card ${sel}" data-node-id="${n.id}">
            <div class="node-left">
              <span class="node-flag">${flagEmoji(n.country_code)}</span>
              <div>
                <div class="node-title">${n.name}</div>
                <div class="node-sub">${n.region} · Нагрузка ${n.load_percent}%</div>
              </div>
            </div>
            <div class="node-ping">${n.latency_ms} ms</div>
          </div>`;
      })
      .join("");

    box.querySelectorAll(".node-card").forEach((el) => {
      el.addEventListener("click", async () => {
        const picked = currentManifest.nodes.find((x) => x.id === el.dataset.nodeId);
        if (!picked) return;
        selectedNode = picked;
        renderNodes();
        if (isConnected) {
          await connectSelectedNode();
        }
      });
    });
  }

  async function loadSubscription(token) {
    const manifest = await appApi("/api/app/subscription", {
      method: "POST",
      body: JSON.stringify({
        control_plane_url: controlPlaneURL,
        token,
      }),
    });
    currentManifest = manifest;
    $("sub-user-badge").textContent = `${manifest.user_name} · VIP ${manifest.assigned_ip}`;
    selectedNode =
      manifest.nodes.find((n) => n.id === manifest.recommended_node_id) || manifest.nodes[0] || null;
    renderNodes();
    localStorage.setItem("astra_sub_token", token);
  }

  async function connectSelectedNode() {
    if (!selectedNode) {
      $("sub-drawer").classList.remove("hidden");
      return;
    }
    $("power-label").textContent = "СОЕДИНЕНИЕ...";
    const transportMode = $("transport-select") ? $("transport-select").value : "auto";
    const splitApps = Array.from(document.querySelectorAll(".split-cb:checked")).map((el) => el.value);
    const killSwitch = $("kill-switch-cb") ? $("kill-switch-cb").checked : true;
    try {
      const res = await appApi("/api/app/connect", {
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
      $("tel-rtt").textContent = `${res.rtt_ms.toFixed(2)} ms`;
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
    try {
      const res = await appApi("/api/app/ping", { method: "POST" });
      $("tel-rx").textContent = formatBytes(res.rx_bytes);
      $("tel-tx").textContent = formatBytes(res.tx_bytes);
      if (res.avg_rtt_ms > 0) {
        $("tel-rtt").textContent = `${res.avg_rtt_ms.toFixed(2)} ms`;
      }
    } catch (err) {
      alert(err.message);
    }
  });

  function updateSplitButtonCount() {
    if (!$("toggle-split-btn")) return;
    const cnt = document.querySelectorAll(".split-cb:checked").length;
    $("toggle-split-btn").textContent = `Приложения (${cnt})`;
  }
  updateSplitButtonCount();

  if ($("toggle-split-btn")) {
    $("toggle-split-btn").addEventListener("click", () => {
      $("split-drawer").classList.toggle("hidden");
    });
  }
  if ($("close-split-btn")) {
    $("close-split-btn").addEventListener("click", () => {
      $("split-drawer").classList.add("hidden");
    });
  }
  if ($("save-split-btn")) {
    $("save-split-btn").addEventListener("click", async () => {
      updateSplitButtonCount();
      $("split-drawer").classList.add("hidden");
      if (isConnected) {
        await connectSelectedNode();
      }
    });
  }
  if ($("transport-select")) {
    $("transport-select").addEventListener("change", async () => {
      if (isConnected) {
        await connectSelectedNode();
      }
    });
  }

  $("toggle-sub-drawer").addEventListener("click", () => {
    $("sub-drawer").classList.toggle("hidden");
  });
  $("close-drawer-btn").addEventListener("click", () => {
    $("sub-drawer").classList.add("hidden");
  });

  $("sub-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    $("sub-error").classList.add("hidden");
    try {
      await loadSubscription($("sub-token-input").value.trim());
      $("sub-drawer").classList.add("hidden");
    } catch (err) {
      $("sub-error").textContent = err.message;
      $("sub-error").classList.remove("hidden");
    }
  });

  async function pollStatus() {
    try {
      const st = await appApi("/api/app/status");
      isConnected = !!st.connected;
      if (isConnected) {
        const protoTag = (st.transport || "udp").toUpperCase();
        $("conn-pill").textContent = `Защищено (${protoTag}) · ${st.node_name || "AstraVPN"}`;
        $("conn-pill").className = "conn-pill connected";
        $("conn-timer").textContent = formatHMS(st.uptime_seconds || 0);
        $("conn-vip").textContent = `VIP: ${st.assigned_ip} · ${protoTag === "TLS" ? "TLS 1.3 Anti-DPI" : "UDP AES-256-GCM"}`;
        $("power-btn").classList.add("connected");
        $("orb-ring").classList.add("active");
        $("power-label").textContent = "ОТКЛЮЧИТЬ";
        $("vpn-key-badge").classList.remove("hidden");
        $("ping-burst-btn").classList.remove("hidden");
        $("tel-rx").textContent = formatBytes(st.rx_bytes);
        $("tel-tx").textContent = formatBytes(st.tx_bytes);
        if (st.rtt_ms > 0) {
          $("tel-rtt").textContent = `${st.rtt_ms.toFixed(2)} ms`;
        }
      } else {
        $("conn-pill").textContent = "Туннель отключён";
        $("conn-pill").className = "conn-pill disconnected";
        $("conn-timer").textContent = "00:00:00";
        $("conn-vip").textContent = "Ваш трафик идёт напрямую";
        $("power-btn").classList.remove("connected");
        $("orb-ring").classList.remove("active");
        $("power-label").textContent = "ПОДКЛЮЧИТЬ";
        $("vpn-key-badge").classList.add("hidden");
        $("ping-burst-btn").classList.add("hidden");
        $("tel-rtt").textContent = "—";
      }
    } catch {
      // ignore transient error
    }
  }

  async function init() {
    try {
      const boot = await appApi("/api/app/bootstrap");
      controlPlaneURL = boot.default_control_plane || "";
      const savedToken = localStorage.getItem("astra_sub_token") || boot.demo_sub_token || "";
      if (savedToken) {
        $("sub-token-input").value = savedToken;
        await loadSubscription(savedToken).catch(() => {});
      }
    } catch {
      // ignore bootstrap error
    }
    await pollStatus();
    setInterval(pollStatus, 1000);
  }

  init();
})();
