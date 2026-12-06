const resultsGrid = document.getElementById('resultsGrid');
const listTitle = document.getElementById('listTitle');
const detailContent = document.getElementById('detailContent');
const errorBanner = document.getElementById('errorBanner');
const deviceStatus = document.getElementById('deviceStatus');

function showError(err) {
    errorBanner.textContent = typeof err === 'string' ? err : JSON.stringify(err);
    errorBanner.classList.remove('hidden');
}

function clearError() {
    errorBanner.classList.add('hidden');
    errorBanner.textContent = '';
}

async function apiFetch(url, options) {
    clearError();
    const res = await fetch(url, options);
    const data = await res.json();
    if (!res.ok) {
        const msg = data.code ? `[${data.code}] ${data.message}` : `HTTP ${res.status}`;
        showError(msg);
        throw new Error(msg);
    }
    return data;
}

async function loadDeviceStatus() {
    try {
        const d = await apiFetch('/api/hongguo/device');
        deviceStatus.textContent = `Device: ${d.maskedDeviceId} (${d.deviceModel || 'unknown'}) · Signer: ${d.signerMode}`;
    } catch (_) {
        deviceStatus.textContent = 'Device unavailable';
    }
}

document.getElementById('resetDeviceBtn').addEventListener('click', async () => {
    await apiFetch('/api/hongguo/device/reset', { method: 'POST' });
    await loadDeviceStatus();
});

document.getElementById('searchForm').addEventListener('submit', async (e) => {
    e.preventDefault();
    const q = document.getElementById('searchInput').value.trim();
    const filter = document.getElementById('filterSelect').value;
    if (!q) return;
    listTitle.textContent = `Tìm kiếm: "${q}"`;
    const params = new URLSearchParams({ q });
    if (filter) params.set('filter', filter);
    const page = await apiFetch(`/api/hongguo/search?${params.toString()}`);
    renderSeriesList(page.items || []);
});

document.querySelectorAll('.tab-btn').forEach(btn => {
    btn.addEventListener('click', async () => {
        document.querySelectorAll('.tab-btn').forEach(b => b.classList.remove('active'));
        btn.classList.add('active');
        const action = btn.dataset.action;
        if (action === 'discover') {
            listTitle.textContent = 'Khám phá (Recommend)';
            const page = await apiFetch('/api/hongguo/discover');
            renderSeriesList(page.items || []);
        } else if (action === 'rank') {
            listTitle.textContent = 'Bảng xếp hạng';
            const page = await apiFetch('/api/hongguo/rank/short');
            renderSeriesList((page.items || []).map(r => r && r.series).filter(Boolean));
        } else if (action === 'newReleases') {
            listTitle.textContent = 'Mới ra mắt';
            const page = await apiFetch('/api/hongguo/new-releases');
            renderSeriesList(page.items || []);
        } else if (action === 'categories') {
            listTitle.textContent = 'Danh mục';
            const tabs = await apiFetch('/api/hongguo/categories');
            resultsGrid.innerHTML = tabs.map(t =>
                `<div class="card"><div class="card-title">${escapeHtml(t.name)}</div><div class="card-meta">${escapeHtml(t.categoryId)} · ${escapeHtml(t.group)}</div></div>`
            ).join('');
        } else if (action === 'hotSearch') {
            listTitle.textContent = 'Hot Search';
            const data = await apiFetch('/api/hongguo/hot-search');
            resultsGrid.innerHTML = `<pre class="code-box">${escapeHtml(JSON.stringify(data, null, 2))}</pre>`;
        }
    });
});

resultsGrid.addEventListener('click', (e) => {
    const card = e.target.closest('.card[data-series-id]');
    if (card) {
        openSeries(card.dataset.seriesId);
    }
});

detailContent.addEventListener('click', (e) => {
    const playBtn = e.target.closest('button[data-play-episode]');
    if (playBtn) {
        playEpisode(playBtn.dataset.playEpisode);
        return;
    }
    const jsonBtn = e.target.closest('button[data-episode-id]');
    if (jsonBtn) {
        resolvePlayback(jsonBtn.dataset.episodeId);
    }
});

function renderSeriesList(items) {
    if (!items.length) {
        resultsGrid.innerHTML = '<div class="detail-empty">Không có dữ liệu.</div>';
        return;
    }
    resultsGrid.innerHTML = items.map(s => `
        <div class="card" data-series-id="${escapeHtml(s.id)}">
            <div class="card-title">${escapeHtml(s.title || s.id)}</div>
            <div class="card-meta">${escapeHtml(s.category || 'ShortPlay')} · ${s.episodeCount || 0} tập</div>
            <div class="card-meta">${escapeHtml(s.summary || '').slice(0, 72)}</div>
        </div>
    `).join('');
}

async function openSeries(seriesId) {
    detailContent.innerHTML = 'Đang tải danh sách tập...';
    const [detail, epPage] = await Promise.all([
        apiFetch(`/api/hongguo/series/${encodeURIComponent(seriesId)}`),
        apiFetch(`/api/hongguo/series/${encodeURIComponent(seriesId)}/episodes`)
    ]);
    const eps = epPage.items || [];
    detailContent.innerHTML = `
        <div><strong>${escapeHtml(detail.title || seriesId)}</strong></div>
        <div class="card-meta" style="margin:6px 0 10px">${escapeHtml(detail.summary || '')}</div>
        <div id="playerContainer" class="hidden" style="margin-bottom:12px">
            <video id="videoPlayer" controls playsinline style="width:100%;max-height:420px;border-radius:8px;background:#000"></video>
        </div>
        <div class="episode-list">
            ${eps.map(ep => `
                <div class="episode-row">
                    <span>Tập ${ep.index}: ${escapeHtml(ep.title || ep.id)}</span>
                    <div style="display:flex;gap:6px">
                        <button class="btn-primary" data-play-episode="${escapeHtml(ep.id)}">Xem</button>
                        <a class="btn-secondary" style="text-decoration:none" href="/api/hongguo/stream/${encodeURIComponent(ep.id)}?download=true">Tải</a>
                        <button class="btn-secondary" data-episode-id="${escapeHtml(ep.id)}">Key</button>
                    </div>
                </div>
            `).join('')}
        </div>
        <div id="playbackBox"></div>
    `;
}

function playEpisode(episodeId) {
    clearError();
    const container = document.getElementById('playerContainer');
    const video = document.getElementById('videoPlayer');
    container.classList.remove('hidden');
    video.onerror = () => {
        const err = video.error;
        const msg = err && err.code === 4
            ? 'Trình duyệt không giải mã được video này (codec HEVC/bytevc1). Bạn có thể bấm "Tải" để xem bằng VLC / PotPlayer.'
            : `Không thể phát video (MediaError code=${err ? err.code : 'unknown'})`;
        showError(msg);
    };
    video.src = `/api/hongguo/stream/${encodeURIComponent(episodeId)}`;
    video.play().catch(() => {});
}

async function resolvePlayback(episodeId) {
    const box = document.getElementById('playbackBox');
    box.innerHTML = '<div class="code-box">Đang resolve playback...</div>';
    const pb = await apiFetch(`/api/hongguo/playback/${encodeURIComponent(episodeId)}`);
    box.innerHTML = `<div class="code-box">${escapeHtml(JSON.stringify(pb, null, 2))}</div>`;
}

function escapeHtml(str) {
    return String(str ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
}

loadDeviceStatus();
