import { createClient } from "https://esm.sh/@supabase/supabase-js@2";

const config = window.NOVA_PING_CONFIG || {};
const configured = /^https:\/\/[a-z0-9-]+\.supabase\.co$/i.test(config.SUPABASE_URL || "") &&
  typeof config.SUPABASE_PUBLISHABLE_KEY === "string" &&
  config.SUPABASE_PUBLISHABLE_KEY.startsWith("sb_publishable_") &&
  /^https:\/\//i.test(config.API_BASE_URL || "") &&
  !config.API_BASE_URL.includes("REPLACE_WITH");

const $ = (id) => document.getElementById(id);
const form = $("auth-form");
const emailInput = $("auth-email");
const passwordInput = $("auth-password");
const signInButton = $("sign-in");
const signUpButton = $("sign-up");
const signOutButton = $("sign-out");
const resetPasswordButton = $("reset-password");
const status = $("sync-status");
const authMessage = $("auth-message");
const globalNotice = $("global-notice");
const apiBase = (config.API_BASE_URL || "").replace(/\/$/, "");
let supabase = null;
let activeSession = null;

function setStatus(message, isError = false) {
  status.textContent = message;
  status.style.color = isError ? "var(--red)" : "var(--muted)";
}

function setBusy(busy) {
  signInButton.disabled = busy;
  signUpButton.disabled = busy;
  signOutButton.disabled = busy;
  resetPasswordButton.disabled = busy;
}

function clearOverview() {
  $("latency").textContent = "—";
  $("jitter").textContent = "—";
  $("loss").textContent = "—";
  $("series").textContent = "—";
  $("history-rows").replaceChildren();
  $("empty-history").hidden = false;
  const chart = document.querySelector(".chart-wrap");
  chart.replaceChildren(Object.assign(document.createElement("div"), {
    className: "empty",
    textContent: "Aucune session cloud synchronisée.",
  }));
  const ring = document.querySelector(".quality");
  ring.replaceChildren(Object.assign(document.createElement("p"), {
    textContent: "Les mesures apparaîtront après la première synchronisation Android autorisée.",
  }));
}

function prettyTarget(id) {
  const names = {
    google_connectivity: "Google Connectivity",
    cloudflare: "Cloudflare",
    microsoft: "Microsoft",
  };
  return names[id] || id;
}

function setMetric(id, value, unit = "") {
  const node = $(id);
  node.replaceChildren(document.createTextNode(value));
  if (unit) {
    const span = document.createElement("span");
    span.textContent = " " + unit;
    node.append(span);
  }
}

function drawCycleChart(values) {
  const chart = document.querySelector(".chart-wrap");
  chart.replaceChildren();
  if (!values.length) {
    chart.textContent = "Aucune médiane de cycle disponible.";
    return;
  }
  const width = 600;
  const height = 180;
  const min = Math.min(...values);
  const max = Math.max(...values);
  const range = Math.max(1, max - min);
  const points = values.map((value, index) => {
    const x = values.length === 1 ? width / 2 : (index * width) / (values.length - 1);
    const y = height - 18 - ((value - min) / range) * (height - 36);
    return [x, y];
  });
  const path = points.map(([x, y], index) => (index ? "L" : "M") + x.toFixed(1) + " " + y.toFixed(1)).join(" ");
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  svg.setAttribute("viewBox", "0 0 600 180");
  svg.setAttribute("role", "img");
  svg.setAttribute("aria-label", "Médianes observées des cycles HTTPS");
  for (const y of [25, 70, 115, 160]) {
    const line = document.createElementNS(svg.namespaceURI, "line");
    line.setAttribute("x1", "0"); line.setAttribute("x2", "600");
    line.setAttribute("y1", String(y)); line.setAttribute("y2", String(y));
    line.setAttribute("class", "chart-grid");
    svg.append(line);
  }
  const line = document.createElementNS(svg.namespaceURI, "path");
  line.setAttribute("d", path);
  line.setAttribute("class", "chart-line");
  svg.append(line);
  chart.append(svg);
  const labels = document.querySelector(".chart-labels");
  labels.replaceChildren();
  values.forEach((_, index) => {
    const label = document.createElement("span");
    label.textContent = "Cycle " + (index + 1);
    labels.append(label);
  });
}

function renderSessions(sessions) {
  const rows = $("history-rows");
  rows.replaceChildren();
  $("empty-history").hidden = sessions.length > 0;

  for (const item of sessions) {
    const row = document.createElement("tr");
    const values = [
      (item.sessionId || "").slice(0, 8),
      item.network?.transport || "UNKNOWN",
      String(item.targets?.length || 0) + " cibles",
      "Non évalué",
    ];
    for (const value of values) {
      const cell = document.createElement("td");
      cell.textContent = value;
      row.append(cell);
    }
    const actionCell = document.createElement("td");
    const remove = document.createElement("button");
    remove.type = "button";
    remove.className = "btn secondary";
    remove.textContent = "Supprimer";
    remove.dataset.deleteSession = item.sessionId;
    actionCell.append(remove);
    row.append(actionCell);
    rows.append(row);
  }

  const latest = sessions[0];
  if (!latest) {
    clearOverview();
    return;
  }

  const target = latest.targets?.[0];
  if (target) {
    setMetric("latency", Number(target.medianMs).toFixed(1), "ms");
    setMetric("jitter", Number(target.meanAbsoluteVariationMs).toFixed(1), "ms");
    const failureRate = target.attemptedRequests > 0
      ? (target.failedRequests / target.attemptedRequests * 100).toFixed(1)
      : "—";
    setMetric("loss", failureRate, "%");
    setMetric("series", String(target.cycleMediansMs?.length || 0), "cycles");
    drawCycleChart(target.cycleMediansMs || []);
  }

  const networkCards = document.querySelectorAll("#network .grid .card");
  const networkTargets = latest.targets || [];
  networkTargets.forEach((item, index) => {
    const card = networkCards[index];
    if (!card) return;
    const metric = card.querySelector(".metric");
    if (metric) metric.textContent = Number(item.medianMs).toFixed(1) + " ms";
    const tag = card.querySelector(".tag");
    if (tag) tag.textContent = "HTTPS observé";
  });
  const transportCard = networkCards[3];
  if (transportCard) {
    const metric = transportCard.querySelector(".metric");
    if (metric) metric.textContent = latest.network?.transport || "UNKNOWN";
    const tag = transportCard.querySelector(".tag");
    if (tag) tag.textContent = "Session synchronisée";
  }

  const quality = document.querySelector(".quality");
  quality.replaceChildren();
  const info = document.createElement("div");
  const title = document.createElement("b");
  title.textContent = "Dernière session synchronisée";
  const description = document.createElement("p");
  description.textContent = new Date(latest.capturedAt).toLocaleString();
  info.append(title, description);
  quality.append(info);

  const list = document.querySelector(".list");
  list.replaceChildren();
  for (const checkpoint of latest.targets || []) {
    const entry = document.createElement("div");
    entry.className = "list-row";
    const name = document.createElement("span");
    name.textContent = prettyTarget(checkpoint.id);
    const value = document.createElement("span");
    value.className = "tag neutral";
    value.textContent = Number(checkpoint.medianMs).toFixed(1) + " ms HTTPS";
    entry.append(name, value);
    list.append(entry);
  }
}

async function loadSessions() {
  if (!activeSession?.access_token) return;
  setStatus("Chargement de l'historique cloud…");
  const response = await fetch(apiBase + "/v1/sessions?limit=10", {
    headers: { Authorization: "Bearer " + activeSession.access_token },
    cache: "no-store",
  });
  if (response.status === 401) {
    setStatus("Session expirée. Reconnecte-toi.", true);
    return;
  }
  if (!response.ok) {
    const result = await response.json().catch(() => ({}));
    throw new Error(result.error?.message || "API indisponible (" + response.status + ").");
  }
  const result = await response.json();
  renderSessions(Array.isArray(result.sessions) ? result.sessions : []);
  setStatus((result.sessions?.length || 0) + " session(s) cloud chargée(s).");
  globalNotice.textContent = "Données provenant de NOVA PING Cloud. Les temps affichés sont des réponses HTTPS vers des points de contrôle, pas le ping en partie.";
}

async function applyAuthSession(session) {
  activeSession = session;
  const signedIn = Boolean(session?.access_token);
  emailInput.disabled = signedIn;
  passwordInput.disabled = signedIn;
  signInButton.hidden = signedIn;
  signUpButton.hidden = signedIn;
  signOutButton.hidden = !signedIn;
  $("account-avatar").textContent = signedIn ? (session.user?.email || "N").slice(0, 1).toUpperCase() : "?";
  document.querySelector(".app")?.classList.toggle("locked", !signedIn);
  if (!signedIn) {
    authMessage.textContent = "Connexion obligatoire pour accéder à la console NOVA PING et à ton historique cloud privé.";
    clearOverview();
    setStatus("Non connecté. La console reste verrouillée.");
    return;
  }
  authMessage.textContent = "Compte connecté : " + (session.user?.email || "utilisateur");
  await loadSessions();
}

if (!configured) {
  clearOverview();
  form.addEventListener("submit", (event) => event.preventDefault());
  signUpButton.disabled = true;
  signInButton.disabled = true;
  resetPasswordButton.disabled = true;
  emailInput.disabled = true;
  passwordInput.disabled = true;
  authMessage.textContent = "Configuration requise : renseigne les valeurs publiques Supabase et l’URL de l’API dans config.js. Aucun secret privé ne doit être placé dans ce fichier.";
  setStatus("Configuration cloud absente. Le tableau de bord reste en mode non connecté.");
} else {
  supabase = createClient(config.SUPABASE_URL, config.SUPABASE_PUBLISHABLE_KEY, {
    auth: { persistSession: true, autoRefreshToken: true, detectSessionInUrl: true },
  });

  form.addEventListener("submit", async (event) => {
    event.preventDefault();
    setBusy(true);
    const { error } = await supabase.auth.signInWithPassword({
      email: emailInput.value.trim(),
      password: passwordInput.value,
    });
    if (error) setStatus(error.message, true);
    setBusy(false);
  });

  signUpButton.addEventListener("click", async () => {
    if (!form.reportValidity()) return;
    setBusy(true);
    try {
      const { data, error } = await supabase.auth.signUp({
        email: emailInput.value.trim(),
        password: passwordInput.value,
      });
      if (error) setStatus(error.message, true);
      else if (!data.session) setStatus("Compte créé. Vérifie ton e-mail pour confirmer l’adresse avant de te connecter.");
      else setStatus("Compte créé et connecté.");
    } catch {
      setStatus("Inscription indisponible. Réessaie dans un instant.", true);
    } finally {
      setBusy(false);
    }
  });

  resetPasswordButton.addEventListener("click", async () => {
    const email = emailInput.value.trim();
    if (!email) {
      setStatus("Saisis ton adresse e-mail pour recevoir le lien de réinitialisation.", true);
      return;
    }
    setBusy(true);
    const { error } = await supabase.auth.resetPasswordForEmail(email, {
      redirectTo: window.location.origin,
    });
    if (error) setStatus(error.message, true);
    else setStatus("Si cette adresse est autorisée, un e-mail de réinitialisation va être envoyé.");
    setBusy(false);
  });

  signOutButton.addEventListener("click", async () => {
    setBusy(true);
    const { error } = await supabase.auth.signOut();
    if (error) setStatus(error.message, true);
    setBusy(false);
  });

  $("history-rows").addEventListener("click", async (event) => {
    const button = event.target.closest("[data-delete-session]");
    if (!button || !activeSession?.access_token) return;
    if (!confirm("Supprimer cette session du cloud ? L’historique local Android ne sera pas modifié.")) return;
    button.disabled = true;
    try {
      const response = await fetch(apiBase + "/v1/sessions/" + encodeURIComponent(button.dataset.deleteSession), {
        method: "DELETE",
        headers: { Authorization: "Bearer " + activeSession.access_token },
      });
      if (!response.ok) throw new Error("Suppression refusée (" + response.status + ").");
      await loadSessions();
    } catch (error) {
      setStatus(error.message, true);
      button.disabled = false;
    }
  });

  window.addEventListener("nova-refresh", () => {
    if (!activeSession) {
      setStatus("Connecte-toi pour charger les sessions.", true);
      return;
    }
    loadSessions().catch((error) => setStatus(error.message, true));
  });

  supabase.auth.onAuthStateChange((_event, session) => {
    queueMicrotask(() => applyAuthSession(session).catch((error) => setStatus(error.message, true)));
  });

  supabase.auth.getSession().then(({ data, error }) => {
    if (error) setStatus(error.message, true);
    return applyAuthSession(data?.session || null);
  }).catch((error) => setStatus(error.message, true));
}
