(() => {
  let peersCache = [];
  let nodesCache = [];
  let ordersCache = [];
  let currentExportData = null;
  let pollTimer = null;

  const $ = (id) => document.getElementById(id);

  function countryFlag(cc) {
    if (!cc || cc.length !== 2) return "🌐";
    const upper = cc.toUpperCase();
    return String.fromCodePoint(...[...upper].map((c) => 127397 + c.charCodeAt(0)));
  }

  function showToast(msg) {
    const t = $("toast");
    t.textContent = msg;
    t.classList.remove("hidden");
    clearTimeout(t._timer);
    t._timer = setTimeout(() => t.classList.add("hidden"), 2800);
  }

  function formatBytes(bytes) {
    if (!bytes || bytes <= 0) return "0 B";
    const units = ["B", "KB", "MB", "GB", "TB"];
    const i = Math.min(Math.floor(Math.log(bytes) / Math.log(1024)), units.length - 1);
    const val = bytes / Math.pow(1024, i);
    return `${val.toFixed(i === 0 ? 0 : 2)} ${units[i]}`;
  }

  function formatDuration(sec) {
    if (sec < 60) return `${sec} сек`;
    const m = Math.floor(sec / 60);
    const s = sec % 60;
    if (m < 60) return `${m} мин ${s} с`;
    const h = Math.floor(m / 60);
    return `${h} ч ${m % 60} мин`;
  }

  function escapeHTML(str) {
    if (!str) return "";
    return String(str)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  async function api(path, opts = {}) {
    const res = await fetch(path, {
      credentials: "include",
      headers: {
        "Content-Type": "application/json",
        ...(opts.headers || {}),
      },
      ...opts,
    });
    if (res.status === 401) {
      $("login-overlay").classList.remove("hidden");
      throw new Error("Требуется авторизация");
    }
    const data = await res.json().catch(() => ({}));
    if (!res.ok) {
      throw new Error(data.error || `HTTP ${res.status}`);
    }
    return data;
  }

  // Navigation Tabs
  document.querySelectorAll(".nav-item").forEach((btn) => {
    btn.addEventListener("click", () => {
      document.querySelectorAll(".nav-item").forEach((b) => b.classList.remove("active"));
      document.querySelectorAll(".tab-panel").forEach((p) => p.classList.remove("active"));
      btn.classList.add("active");
      const tab = btn.dataset.tab;
      $(`tab-${tab}`).classList.add("active");

      const titles = {
        dashboard: ["Мониторинг Control Plane", "Управление подписками Android-приложения, кластером VPN-нод и шифрованием"],
        peers: ["Подписки и Клиенты", "Коды подписок sub_... для входа в Android-приложение, лимиты и блокировка"],
        nodes: ["Узлы кластера (Data Plane)", "Масштабирование локаций и стран: подключение дополнительных VPS-серверов"],
        billing: ["TG-Бот, Продажи и Вебхуки", "Автоматическая выдача подписок, 3-дневный Trial и продление после оплаты (SQLite WAL)"],
        protocol: ["Протокол и E2E Самотест", "Живая диагностика Dual-Transport (UDP + TCP/TLS 1.3 Fallback) и Android SDK"],
        settings: ["Настройки Primary-узла", "Конфигурация основного VPN-сервера и сетевых параметров"],
      };
      if (titles[tab]) {
        $("page-heading").textContent = titles[tab][0];
        $("page-subheading").textContent = titles[tab][1];
      }
      if (tab === "settings") loadSettings();
    });
  });

  // Modal helpers
  document.querySelectorAll("[data-close]").forEach((btn) => {
    btn.addEventListener("click", () => {
      $(btn.dataset.close).classList.add("hidden");
    });
  });

  $("open-create-peer-btn").addEventListener("click", () => {
    $("create-peer-modal").classList.remove("hidden");
    $("cp-name").focus();
  });

  $("open-create-node-btn").addEventListener("click", () => {
    $("node-deploy-result").classList.add("hidden");
    $("create-node-modal").classList.remove("hidden");
    $("cn-name").focus();
  });

  // Copy buttons
  document.querySelectorAll("[data-copy]").forEach((btn) => {
    btn.addEventListener("click", async () => {
      const target = $(btn.dataset.copy);
      try {
        await navigator.clipboard.writeText(target.value);
        showToast("Скопировано в буфер обмена");
      } catch {
        target.select();
        document.execCommand("copy");
        showToast("Скопировано");
      }
    });
  });

  $("download-cfg-btn").addEventListener("click", () => {
    if (!currentExportData) return;
    const blob = new Blob([currentExportData.config_json], { type: "application/json" });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    const safeName = (currentExportData.profile.profile_name || "astravpn").replace(/[^a-zA-Z0-9_-]/g, "_");
    a.href = url;
    a.download = `${safeName}.astravpn.json`;
    a.click();
    URL.revokeObjectURL(url);
  });

  // Login handling
  $("login-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    $("login-error").classList.add("hidden");
    const password = $("login-password").value;
    try {
      await api("/api/auth/login", {
        method: "POST",
        body: JSON.stringify({ password }),
      });
      $("login-overlay").classList.add("hidden");
      $("login-password").value = "";
      await refreshAll();
      await loadSettings();
      await loadBankTransferSettings();
      startPolling();
    } catch (err) {
      $("login-error").textContent = err.message;
      $("login-error").classList.remove("hidden");
    }
  });

  $("logout-btn").addEventListener("click", async () => {
    await api("/api/auth/logout", { method: "POST" });
    $("login-overlay").classList.remove("hidden");
  });

  // Overview & Chart rendering
  function drawTelemetryChart(samples) {
    const canvas = $("traffic-canvas");
    if (!canvas) return;
    const ctx = canvas.getContext("2d");
    const w = canvas.width;
    const h = canvas.height;
    ctx.clearRect(0, 0, w, h);

    ctx.strokeStyle = "rgba(148, 163, 184, 0.12)";
    ctx.lineWidth = 1;
    for (let i = 1; i <= 3; i++) {
      const y = (h / 4) * i;
      ctx.beginPath();
      ctx.moveTo(0, y);
      ctx.lineTo(w, y);
      ctx.stroke();
    }

    if (!samples || samples.length < 2) {
      ctx.fillStyle = "#64748b";
      ctx.font = "13px sans-serif";
      ctx.fillText("Сбор телеметрии...", 16, h / 2);
      return;
    }

    let maxVal = 1024;
    for (const s of samples) {
      if (s.rx_bps > maxVal) maxVal = s.rx_bps;
      if (s.tx_bps > maxVal) maxVal = s.tx_bps;
    }
    maxVal *= 1.15;

    const plotSeries = (key, stroke, fill) => {
      const stepX = w / Math.max(samples.length - 1, 1);
      ctx.beginPath();
      samples.forEach((pt, idx) => {
        const x = idx * stepX;
        const y = h - 12 - (pt[key] / maxVal) * (h - 28);
        if (idx === 0) ctx.moveTo(x, y);
        else ctx.lineTo(x, y);
      });
      ctx.strokeStyle = stroke;
      ctx.lineWidth = 2.2;
      ctx.stroke();

      ctx.lineTo(w, h - 12);
      ctx.lineTo(0, h - 12);
      ctx.closePath();
      ctx.fillStyle = fill;
      ctx.fill();
    };

    plotSeries("rx_bps", "#3b82f6", "rgba(59, 130, 246, 0.16)");
    plotSeries("tx_bps", "#10b981", "rgba(16, 185, 129, 0.14)");

    ctx.fillStyle = "#94a3b8";
    ctx.font = "11px monospace";
    ctx.fillText(`Пик окна: ${formatBytes(maxVal)}/s`, 10, 16);
  }

  function renderOverview(data) {
    $("stat-active").textContent = data.active_sessions;
    $("stat-peers-sub").textContent = `из ${data.total_peers} подписок (${data.enabled_peers} активны)`;
    $("stat-nodes").textContent = data.total_nodes || 1;
    $("stat-rx").textContent = formatBytes((data.all_time_rx_bytes || 0) + (data.all_time_tx_bytes || 0));
    $("stat-tx").textContent = `RX: ${formatBytes(data.all_time_rx_bytes)} · TX: ${formatBytes(data.all_time_tx_bytes)}`;
    $("stat-tun").textContent = `${Math.round(data.total_revenue_rub || 0)} ₽`;
    $("stat-uptime").textContent = `${data.storage_engine || "SQLite"} · Uptime: ${formatDuration(data.uptime_seconds)}`;

    $("sb-ifname").textContent = `${data.tun_interface} (${data.storage_engine || data.tun_mode})`;
    $("sb-udp").textContent = `UDP ${data.listen_udp}${data.listen_tls ? " · TLS " + data.listen_tls : ""}`;
    $("nav-peer-badge").textContent = data.total_peers;
    $("nav-node-badge").textContent = data.total_nodes || 1;
    if ($("nav-order-badge")) $("nav-order-badge").textContent = data.total_orders || 0;

    $("info-endpoint").textContent = `${data.public_endpoint}${data.public_tls_endpoint ? " / TLS " + data.public_tls_endpoint : ""}`;
    $("info-subnet").textContent = data.subnet_cidr;
    $("info-mtu").textContent = `${data.mtu} / Morphing ${data.obfuscation ? "ON" : "OFF"}`;
    $("info-pubkey").textContent = data.server_public_key;
    $("info-pubkey").title = data.server_public_key;

    drawTelemetryChart(data.telemetry || []);

    const sessBox = $("active-sessions-box");
    if (!data.sessions || data.sessions.length === 0) {
      sessBox.innerHTML = `<p class="empty-hint">Нет активных туннелей в данный момент.</p>`;
    } else {
      sessBox.innerHTML = `
        <table>
          <thead>
            <tr>
              <th>Клиент</th>
              <th>VIP</th>
              <th>UDP Endpoint</th>
              <th>Трафик сессии</th>
            </tr>
          </thead>
          <tbody>
            ${data.sessions
              .map(
                (s) => `
              <tr>
                <td><strong>${escapeHTML(s.peer_name)}</strong></td>
                <td><code>${escapeHTML(s.assigned_ip)}</code></td>
                <td><code>${escapeHTML(s.remote_endpoint)}</code></td>
                <td>↓ ${formatBytes(s.session_bytes_tx)} / ↑ ${formatBytes(s.session_bytes_rx)}</td>
              </tr>`
              )
              .join("")}
          </tbody>
        </table>`;
    }

    const evBox = $("events-log-box");
    if (!data.events || data.events.length === 0) {
      evBox.innerHTML = `<p class="empty-hint">Журнал пуст</p>`;
    } else {
      evBox.innerHTML = data.events
        .slice(0, 20)
        .map((ev) => {
          const t = new Date(ev.time).toLocaleTimeString("ru-RU");
          return `<div class="log-entry log-lvl-${escapeHTML(ev.level)}">
            <span class="muted">[${t}]</span> <strong>${escapeHTML(ev.level)}</strong> ${escapeHTML(ev.message)}
          </div>`;
        })
        .join("");
    }
  }

  function renderPeersTable() {
    const q = ($("peer-search").value || "").trim().toLowerCase();
    const filtered = peersCache.filter((p) => {
      if (!q) return true;
      return (
        p.name.toLowerCase().includes(q) ||
        p.assigned_ip.toLowerCase().includes(q) ||
        (p.subscription_token && p.subscription_token.toLowerCase().includes(q)) ||
        (p.note && p.note.toLowerCase().includes(q))
      );
    });

    const wrap = $("peers-table-wrap");
    if (filtered.length === 0) {
      wrap.innerHTML = `<p class="empty-hint">Подписки не найдены. Нажмите «+ Новая подписка», чтобы выпустить токен для Android-клиента.</p>`;
      return;
    }

    wrap.innerHTML = `
      <table>
        <thead>
          <tr>
            <th>Пользователь</th>
            <th>Код подписки (Android)</th>
            <th>Статус</th>
            <th>Устройства</th>
            <th>Трафик / Квота</th>
            <th>Действия</th>
          </tr>
        </thead>
        <tbody>
          ${filtered
            .map((p) => {
              let chip = `<span class="status-chip chip-idle">Офлайн</span>`;
              if (!p.allowed) {
                chip = `<span class="status-chip chip-blocked">Блок (${escapeHTML(p.block_reason)})</span>`;
              } else if (p.online) {
                chip = `<span class="status-chip chip-online">● Онлайн</span>`;
              }

              const usedBytes = (p.bytes_rx || 0) + (p.bytes_tx || 0);
              const quotaStr = p.traffic_limit_gb > 0 ? `${p.traffic_limit_gb} GB` : "Безлимит";

              return `
                <tr>
                  <td>
                    <div><strong>${escapeHTML(p.name)}</strong></div>
                    ${p.note ? `<div class="muted">${escapeHTML(p.note)}</div>` : ""}
                  </td>
                  <td><code>${escapeHTML(p.subscription_token)}</code></td>
                  <td>${chip}</td>
                  <td>
                    <div><strong>${p.devices_used || 0} / ${p.max_devices || 3}</strong></div>
                    <div class="muted"><code>${escapeHTML(p.assigned_ip)}</code></div>
                  </td>
                  <td>${formatBytes(usedBytes)} <span class="muted">/ ${quotaStr}</span></td>
                  <td>
                    <div class="actions-cell">
                      <button class="btn btn-primary btn-sm" data-action="config" data-id="${p.id}">Подписка / QR</button>
                      <button class="btn btn-secondary btn-sm" data-action="reset-devs" data-id="${p.id}">Сброс устр.</button>
                      <button class="btn btn-secondary btn-sm" data-action="toggle" data-id="${p.id}" data-enabled="${p.enabled}">
                        ${p.enabled ? "Выкл" : "Вкл"}
                      </button>
                      <button class="btn btn-danger btn-sm" data-action="delete" data-id="${p.id}">Удалить</button>
                    </div>
                  </td>
                </tr>`;
            })
            .join("")}
        </tbody>
      </table>`;

    wrap.querySelectorAll("button[data-action]").forEach((btn) => {
      btn.addEventListener("click", () => handlePeerAction(btn.dataset.action, btn.dataset.id, btn.dataset));
    });
  }

  function renderNodesTable() {
    const wrap = $("nodes-table-wrap");
    if (!nodesCache || nodesCache.length === 0) {
      wrap.innerHTML = `<p class="empty-hint">Нет зарегистрированных узлов.</p>`;
      return;
    }

    wrap.innerHTML = `
      <table>
        <thead>
          <tr>
            <th>Локация</th>
            <th>Статус</th>
            <th>UDP Endpoint</th>
            <th>Нагрузка / Сессии</th>
            <th>Agent Token</th>
            <th>Действия</th>
          </tr>
        </thead>
        <tbody>
          ${nodesCache
            .map((n) => {
              const chip =
                n.status === "online"
                  ? `<span class="status-chip chip-online">● Online</span>`
                  : `<span class="status-chip chip-idle">Standby (ожидает агент)</span>`;
              return `
                <tr>
                  <td>
                    <div><strong>${countryFlag(n.country_code)} ${escapeHTML(n.name)}</strong></div>
                    <div class="muted">${escapeHTML(n.region)} ${n.is_local ? "· Primary Node" : "· Remote Agent"}</div>
                  </td>
                  <td>${chip}</td>
                  <td><code>${escapeHTML(n.endpoint)}</code></td>
                  <td>${n.load_percent}% · ${n.active_sessions} сессий</td>
                  <td>${n.is_local ? `<span class="muted">Встроенный</span>` : `<code>${escapeHTML(n.agent_token || "")}</code>`}</td>
                  <td>
                    ${
                      n.is_local
                        ? `<span class="muted">Основной узел</span>`
                        : `<button class="btn btn-danger btn-sm" data-del-node="${n.id}">Удалить</button>`
                    }
                  </td>
                </tr>`;
            })
            .join("")}
        </tbody>
      </table>`;

    wrap.querySelectorAll("button[data-del-node]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        try {
          await api(`/api/nodes/${btn.dataset.delNode}`, { method: "DELETE" });
          showToast("Узел удалён из кластера");
          await refreshAll();
        } catch (err) {
          showToast(err.message);
        }
      });
    });
  }

  $("peer-search").addEventListener("input", renderPeersTable);

  async function handlePeerAction(action, id, dataset) {
    try {
      if (action === "config") {
        const data = await api(`/api/peers/${id}/config`);
        currentExportData = data;
        $("cfg-modal-title").textContent = `Доступ клиента — ${data.profile.profile_name}`;
        $("cfg-sub-token").value = data.subscription_token;
        $("cfg-sub-url").value = data.subscription_url;
        $("cfg-uri").value = data.astra_uri;
        $("cfg-json").value = data.config_json;
        if ($("cfg-qr-img")) {
          $("cfg-qr-img").src = data.qr_data_url || `/api/peers/${id}/qr.png`;
        }
        $("config-modal").classList.remove("hidden");
      } else if (action === "toggle") {
        const currentlyEnabled = dataset.enabled === "true";
        await api(`/api/peers/${id}`, {
          method: "PATCH",
          body: JSON.stringify({ enabled: !currentlyEnabled }),
        });
        showToast(!currentlyEnabled ? "Подписка активирована" : "Подписка приостановлена");
        await refreshAll();
      } else if (action === "reset-devs") {
        await api(`/api/peers/${id}/devices/reset`, { method: "POST" });
        showToast("Все привязанные смартфоны отвязаны");
        await refreshAll();
      } else if (action === "rotate") {
        await api(`/api/peers/${id}/rotate`, { method: "POST" });
        showToast("Ключи и код подписки перевыпущены");
        await refreshAll();
      } else if (action === "delete") {
        await api(`/api/peers/${id}`, { method: "DELETE" });
        showToast("Клиент удалён");
        await refreshAll();
      } else if (action === "test") {
        document.querySelector('[data-tab="protocol"]').click();
        await executeSelfTest(id);
      }
    } catch (err) {
      showToast(`Ошибка: ${err.message}`);
    }
  }

  // Create Peer submit
  $("create-peer-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    const payload = {
      name: $("cp-name").value.trim(),
      traffic_limit_gb: parseFloat($("cp-quota").value || "0"),
      expires_in_days: parseInt($("cp-days").value || "0", 10),
      note: $("cp-note").value.trim(),
      morphing_enabled: $("cp-morph").checked,
    };
    try {
      const created = await api("/api/peers", {
        method: "POST",
        body: JSON.stringify(payload),
      });
      $("create-peer-modal").classList.add("hidden");
      $("create-peer-form").reset();
      $("cp-days").value = "30";
      $("cp-quota").value = "0";
      $("cp-morph").checked = true;
      showToast(`Подписка «${created.peer.name}» создана`);
      await refreshAll();
      await handlePeerAction("config", created.peer.id, {});
    } catch (err) {
      showToast(`Ошибка: ${err.message}`);
    }
  });

  // Create Node submit
  $("create-node-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    const payload = {
      name: $("cn-name").value.trim(),
      country_code: $("cn-cc").value.trim().toUpperCase(),
      region: $("cn-region").value.trim(),
      endpoint: $("cn-endpoint").value.trim(),
    };
    try {
      const created = await api("/api/nodes", {
        method: "POST",
        body: JSON.stringify(payload),
      });
      $("cn-deploy-cmd").value = created.deploy_command;
      $("node-deploy-result").classList.remove("hidden");
      showToast(`Узел «${created.node.name}» добавлен в кластер!`);
      await refreshAll();
    } catch (err) {
      showToast(`Ошибка: ${err.message}`);
    }
  });

  // Self-Test (UDP or TLS 1.3 Fallback)
  async function executeSelfTest(peerId = "", transport = "udp") {
    const box = $("diag-result-box");
    box.innerHTML = `<p class="empty-hint">Выполняется рукопожатие X25519+PSK поверх <strong>${transport.toUpperCase()}</strong> и обмен зашифрованными IPv4 ICMP пакетами...</p>`;
    try {
      const { report } = await api("/api/diagnostics/selftest", {
        method: "POST",
        body: JSON.stringify({ peer_id: peerId, transport }),
      });

      box.innerHTML = `
        <div class="diag-summary ${report.overall_success ? "" : "fail"}">
          <strong>${report.overall_success ? `Туннель ${transport.toUpperCase()} полностью исправен (E2E OK)` : "Обнаружена ошибка прохождения трафика"}</strong>
          <div class="muted" style="margin-top:4px;">
            Профиль: <code>${escapeHTML(report.tested_peer_name)}</code> (${escapeHTML(report.assigned_vip)}) ·
            Handshake: <strong>${report.handshake_ms.toFixed(2)} ms</strong> ·
            Средний RTT: <strong>${report.average_rtt_ms.toFixed(2)} ms</strong> ·
            Пакетов: ${report.packets_received}/${report.packets_sent}
          </div>
        </div>
        ${report.steps
          .map(
            (st) => `
          <div class="diag-step">
            <div class="diag-step-top">
              <span>${st.success ? "✓" : "✗"} ${escapeHTML(st.stage)}</span>
              <span>${st.duration_ms.toFixed(2)} ms</span>
            </div>
            <div class="muted">${escapeHTML(st.details)}</div>
          </div>`
          )
          .join("")}
      `;
      await refreshAll();
    } catch (err) {
      box.innerHTML = `<div class="alert-error">${escapeHTML(err.message)}</div>`;
    }
  }

  $("run-diag-btn").addEventListener("click", () => executeSelfTest("", "udp"));
  if ($("run-diag-tls-btn")) {
    $("run-diag-tls-btn").addEventListener("click", () => executeSelfTest("", "tls"));
  }
  $("quick-selftest-btn").addEventListener("click", () => {
    document.querySelector('[data-tab="protocol"]').click();
    executeSelfTest("", "udp");
  });

  // Billing & Telegram Simulator
  function renderOrdersTable(revRub) {
    if ($("billing-revenue-label")) {
      $("billing-revenue-label").textContent = `Подтверждённая выручка (RUB-эквивалент): ${Math.round(revRub || 0)} ₽`;
    }
    const reviewCount = ordersCache.filter((o) => o.provider === "bank_transfer" && o.status === "awaiting_review").length;
    const reviewBadge = $("billing-review-count");
    if (reviewBadge) {
      reviewBadge.textContent = reviewCount ? `Требуют проверки: ${reviewCount}` : "";
      reviewBadge.classList.toggle("hidden", reviewCount === 0);
    }
    const wrap = $("orders-table-wrap");
    if (!wrap) return;
    if (!ordersCache || ordersCache.length === 0) {
      wrap.innerHTML = `<p class="empty-hint">Заказов пока нет. Нажмите кнопку создания заказа выше, чтобы проверить приём платежей и автопродление.</p>`;
      return;
    }
    wrap.innerHTML = `
      <table>
        <thead>
          <tr>
            <th>Заказ</th>
            <th>Telegram ID</th>
            <th>Тариф</th>
            <th>Сумма / Шлюз</th>
            <th>Статус</th>
            <th>Действие / ручная проверка</th>
          </tr>
        </thead>
        <tbody>
          ${ordersCache
            .map((o) => {
              const paid = o.status === "paid";
              const canceled = o.status === "canceled";
              const awaitingReview = o.status === "awaiting_review";
              const chip = paid
                ? `<span class="status-chip chip-online">✓ Оплачен</span>`
                : canceled
                  ? `<span class="status-chip chip-blocked">Отменён</span>`
                  : awaitingReview
                    ? `<span class="status-chip chip-idle">Ожидает проверки</span>`
                    : `<span class="status-chip chip-idle">Ожидает оплаты</span>`;
              const paymentAction = paid
                ? `<span class="muted">Подписка активирована / продлена</span>`
                : canceled
                  ? `<span class="muted">Заказ отменён</span>`
                  : o.provider === "bank_transfer"
                    ? awaitingReview
                      ? `<div class="actions-cell"><span class="muted">Доступ выдан; сверьте поступление. При отсутствии оплаты заблокируйте аккаунт.</span><button class="btn btn-primary btn-sm" data-approve-bank-transfer="${escapeHTML(o.id)}">Подтвердить поступление</button><button class="btn btn-sm" data-block-transfer-peer="${escapeHTML(o.peer_id)}">Заблокировать аккаунт</button></div>`
                      : `<span class="muted">Ожидается перевод пользователя. Нажатие кнопки не означает оплату.</span>`
                    : o.provider === "cryptobot"
                      ? `<span class="muted">Подтверждается подписанным вебхуком Crypto Pay</span>`
                      : `<button class="btn btn-primary btn-sm" data-pay-order="${escapeHTML(o.id)}" data-provider="${escapeHTML(o.provider)}">Провести вебхук оплаты</button>`;
              return `
                <tr>
                  <td><code>${escapeHTML(o.id)}</code></td>
                  <td><code>${o.telegram_user_id}</code></td>
                  <td><strong>${escapeHTML(o.plan_name)}</strong> (+${o.days} дн.)</td>
                  <td>${o.amount} ${escapeHTML(o.currency)} · <code>${escapeHTML(o.provider)}</code></td>
                  <td>${chip}</td>
                  <td>${paymentAction}</td>
                </tr>`;
            })
            .join("")}
        </tbody>
      </table>`;

    wrap.querySelectorAll("button[data-pay-order]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        try {
          const res = await api(`/api/billing/v1/webhook/${btn.dataset.provider}`, {
            method: "POST",
            body: JSON.stringify({
              order_id: btn.dataset.payOrder,
              status: "succeeded",
              external_id: "tx_" + Date.now(),
            }),
          });
          $("sim-bot-output").innerHTML = `<div class="diag-summary">
            <strong>✅ Вебхук обработан! Подписка автоматически создана/продлена.</strong>
            <div class="muted" style="margin-top:4px;">Код клиента для Android: <code>${escapeHTML(res.subscription_token)}</code></div>
          </div>`;
          showToast("Оплата зачислена, подписка продлена!");
          await refreshAll();
        } catch (err) {
          showToast(err.message);
        }
      });
    });

    wrap.querySelectorAll("button[data-block-transfer-peer]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        if (!window.confirm("Заблокировать аккаунт? Доступ клиента будет отключён. Заказ останется на проверке.")) return;
        btn.disabled = true;
        try {
          await api(`/api/peers/${encodeURIComponent(btn.dataset.blockTransferPeer)}`, { method: "PATCH", body: JSON.stringify({ enabled: false }) });
          showToast("Аккаунт заблокирован; заказ остаётся на проверке");
          await refreshAll();
        } catch (err) { btn.disabled = false; showToast(err.message); }
      });
    });

    wrap.querySelectorAll("button[data-approve-bank-transfer]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        const verified = window.confirm(
          "Подтвердите только после личной сверки банковской выписки: вся сумма по заказу действительно поступила на ваш счёт. Заказ будет отмечен оплаченным, повторное продление не произойдёт."
        );
        if (!verified) return;
        btn.disabled = true;
        try {
          await api(`/api/orders/${btn.dataset.approveBankTransfer}/bank-transfer/approve`, { method: "POST" });
          showToast("Перевод подтверждён администратором");
          await refreshAll();
        } catch (err) {
          btn.disabled = false;
          showToast(err.message);
        }
      });
    });
  }

  if ($("sim-trial-btn")) {
    $("sim-trial-btn").addEventListener("click", async () => {
      try {
        const tgId = parseInt($("sim-tg-id").value || "77001122", 10);
        const tgUser = $("sim-tg-user").value.trim() || "tg_user";
        const res = await api("/api/billing/v1/trial", {
          method: "POST",
          body: JSON.stringify({ telegram_user_id: tgId, username: tgUser, display_name: tgUser }),
        });
        $("sim-bot-output").innerHTML = `<div class="diag-summary">
          <strong>🎁 Пробный период 3 дня выдан пользователю @${escapeHTML(tgUser)}!</strong>
          <div class="muted" style="margin-top:4px;">Код подписки: <code>${escapeHTML(res.peer.subscription_token)}</code> · VIP: <code>${escapeHTML(res.peer.assigned_ip)}</code></div>
        </div>`;
        showToast("Trial 3 дня успешно создан");
        await refreshAll();
      } catch (err) {
        $("sim-bot-output").innerHTML = `<div class="alert-error">${escapeHTML(err.message)}</div>`;
      }
    });
  }

  async function createSimulatedOrder(planId, provider) {
    try {
      const tgId = parseInt($("sim-tg-id").value || "77001122", 10);
      const tgUser = $("sim-tg-user").value.trim() || "tg_user";
      const res = await api("/api/billing/v1/orders", {
        method: "POST",
        body: JSON.stringify({
          telegram_user_id: tgId,
          username: tgUser,
          display_name: tgUser,
          plan_id: planId,
          provider,
        }),
      });
      $("sim-bot-output").innerHTML = `<div class="diag-step">
        <strong>🧪 Тестовый заказ <code>${escapeHTML(res.order.id)}</code> создан (${res.order.amount} ${res.order.currency})</strong>
        <div class="muted" style="margin-top:4px;">Нажмите «Провести вебхук оплаты» в таблице ниже, чтобы симулировать тестовый RUB-платёж.</div>
      </div>`;
      await refreshAll();
    } catch (err) {
      showToast(err.message);
    }
  }

  if ($("sim-order-rub-btn")) {
    $("sim-order-rub-btn").addEventListener("click", () => createSimulatedOrder("pro_30d", "yookassa"));
  }

  async function loadBankTransferSettings() {
    try {
      const data = await api("/api/billing/v1/bank-transfer");
      const settings = data.bank_transfer || {};
      $("bt-enabled").checked = !!settings.enabled;
      $("bt-country").value = settings.country || "";
      $("bt-currency").value = settings.currency || "";
      $("bt-bank-name").value = settings.bank_name || "";
      $("bt-recipient").value = settings.recipient || "";
      $("bt-account-details").value = settings.account_details || "";
      $("bt-instructions").value = settings.instructions || "";
      $("bt-qr-payload").value = settings.qr_payload || "";
      const prices = settings.prices || {};
      $("bt-price-30d").value = prices.pro_30d > 0 ? prices.pro_30d : "";
      $("bt-price-90d").value = prices.pro_90d > 0 ? prices.pro_90d : "";
      $("bt-price-365d").value = prices.pro_365d > 0 ? prices.pro_365d : "";
      $("bank-transfer-state").textContent = settings.enabled ? "Включён" : "Выключен";
      $("bank-transfer-state").classList.toggle("chip-online", !!settings.enabled);
      $("bank-transfer-state").classList.toggle("chip-idle", !settings.enabled);
    } catch (err) {
      showToast(`Не удалось загрузить настройки перевода: ${err.message}`);
    }
  }

  $("bank-transfer-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    const payload = {
      enabled: $("bt-enabled").checked,
      country: $("bt-country").value.trim(),
      currency: $("bt-currency").value.trim().toUpperCase(),
      bank_name: $("bt-bank-name").value.trim(),
      recipient: $("bt-recipient").value.trim(),
      account_details: $("bt-account-details").value.trim(),
      instructions: $("bt-instructions").value.trim(),
      qr_payload: $("bt-qr-payload").value,
      prices: {},
    };
    for (const [planId, fieldId] of [
      ["pro_30d", "bt-price-30d"],
      ["pro_90d", "bt-price-90d"],
      ["pro_365d", "bt-price-365d"],
    ]) {
      const amount = $(fieldId).value.trim();
      if (amount !== "") payload.prices[planId] = Number(amount);
    }
    try {
      await api("/api/billing/v1/bank-transfer", {
        method: "PUT",
        body: JSON.stringify(payload),
      });
      await loadBankTransferSettings();
      $("bank-transfer-saved-msg").classList.remove("hidden");
      setTimeout(() => $("bank-transfer-saved-msg").classList.add("hidden"), 2500);
      showToast(payload.enabled ? "Банковский перевод включён" : "Настройки сохранены, метод выключен");
    } catch (err) {
      showToast(`Ошибка: ${err.message}`);
    }
  });

  async function loadSettings() {
    try {
      const st = await api("/api/settings");
      $("set-name").value = st.server_name || "";
      $("set-endpoint").value = st.public_endpoint || "";
      $("set-dns").value = (st.dns_servers || []).join(", ");
      $("set-mtu").value = st.mtu || 1380;
      $("set-obf").checked = !!st.obfuscation;
    } catch (err) {
      showToast(err.message);
    }
  }

  $("settings-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    const dns = $("set-dns")
      .value.split(",")
      .map((s) => s.trim())
      .filter(Boolean);
    try {
      await api("/api/settings", {
        method: "PUT",
        body: JSON.stringify({
          server_name: $("set-name").value.trim(),
          public_endpoint: $("set-endpoint").value.trim(),
          dns_servers: dns,
          mtu: parseInt($("set-mtu").value, 10),
          obfuscation: $("set-obf").checked,
          new_password: $("set-password").value,
        }),
      });
      $("set-password").value = "";
      $("settings-saved-msg").classList.remove("hidden");
      setTimeout(() => $("settings-saved-msg").classList.add("hidden"), 2500);
      await refreshAll();
    } catch (err) {
      showToast(err.message);
    }
  });

  async function refreshAll() {
    const [overview, peerRes, ordersRes] = await Promise.all([
      api("/api/overview"),
      api("/api/peers"),
      api("/api/orders").catch(() => ({ orders: [] })),
    ]);
    peersCache = peerRes.peers || [];
    nodesCache = overview.nodes || [];
    ordersCache = ordersRes.orders || [];
    renderOverview(overview);
    renderPeersTable();
    renderNodesTable();
    renderOrdersTable(overview.total_revenue_rub);
  }

  function startPolling() {
    if (pollTimer) return;
    pollTimer = setInterval(async () => {
      if (!$("login-overlay").classList.contains("hidden")) return;
      try {
        await refreshAll();
      } catch {
        // ignore transient poll error
      }
    }, 2000);
  }

  async function boot() {
    try {
      const auth = await api("/api/auth/status");
      if (!auth.auth_disabled) {
        $("logout-btn").classList.remove("hidden");
      }
      if (!auth.authenticated) {
        $("login-overlay").classList.remove("hidden");
        return;
      }
      await refreshAll();
      await loadSettings();
      await loadBankTransferSettings();
      startPolling();
    } catch {
      $("login-overlay").classList.remove("hidden");
    }
  }

  boot();
})();
