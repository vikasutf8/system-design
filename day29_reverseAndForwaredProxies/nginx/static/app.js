// Cache DOM references once.
const result = document.getElementById("result");
const status = document.getElementById("status");

// Render a response object as readable JSON.
function render(label, data, extra = "") {
  status.textContent = label;
  result.textContent = extra + JSON.stringify(data, null, 2);
}

// GET /api/info through nginx.
async function loadInfo() {
  status.textContent = "loading...";
  try {
    const response = await fetch("/api/info");
    const data = await response.json();
    render(`GET /api/info -> ${response.status}`, data);
  } catch (error) {
    render("error", { error: String(error) });
  }
}

// POST JSON through nginx.
async function postEcho() {
  status.textContent = "posting...";
  try {
    const response = await fetch("/api/echo", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        name: "Browser demo",
        topic: "reverse proxy",
        sentAt: new Date().toISOString(),
      }),
    });
    const data = await response.json();
    render(`POST /api/echo -> ${response.status}`, data);
  } catch (error) {
    render("error", { error: String(error) });
  }
}

// GET /api/cached and show the nginx cache status header.
async function loadCached() {
  status.textContent = "loading...";
  try {
    // Unique query per click forces a fresh key; remove it to observe HIT.
    const response = await fetch(`/api/cached?click=${Date.now()}`);
    const data = await response.json();
    const cacheStatus = response.headers.get("x-cache-status") || "unknown";
    render(
      `GET /api/cached -> ${response.status}`,
      data,
      `X-Cache-Status: ${cacheStatus}\n\n`,
    );
  } catch (error) {
    render("error", { error: String(error) });
  }
}

// Wire the buttons.
document.getElementById("info").addEventListener("click", loadInfo);
document.getElementById("echo").addEventListener("click", postEcho);
document.getElementById("cached").addEventListener("click", loadCached);
