import { Component, OnInit, signal } from '@angular/core';

interface Video { id: string; title: string; channel: string; length: string; thumb: string; }

@Component({
  selector: 'app-root',
  template: `
    @if (!ready()) {
      <div class="hint" style="padding:24px">lädt…</div>
    } @else if (!authed()) {
      <section class="card login">
        <span class="label">Anmelden</span>
        <div class="row"><input class="search" type="text" placeholder="Benutzername" autocomplete="username"
          [value]="loginUser" (input)="loginUser = $any($event.target).value" (keydown.enter)="login()"></div>
        <div class="row"><input class="search" type="password" placeholder="Passwort" autocomplete="current-password"
          [value]="loginPass" (input)="loginPass = $any($event.target).value" (keydown.enter)="login()"></div>
        <div class="row"><button class="primary" (click)="login()">Anmelden</button></div>
        @if (loginErr()) { <span class="hint">{{ loginErr() }}</span> }
      </section>
    } @else {
    <header class="hd">
      <h1>Theo</h1>
      <span class="pill" [class.live]="talking() || listening()">{{ status() }}</span>
    </header>

    @if (off()) {
      <section class="card" style="border:2px solid #e2554f;background:#2a1414">
        <span class="label" style="color:#ff9a95">⛔ TheoHak ist aus</span>
        <span class="hint">Dieser PC wurde zentral ausgeschaltet. Steuerung und Live-Bild sind gesperrt, bis ein Admin ihn auf der Status-Seite wieder anschaltet.</span>
      </section>
    }

    <section class="card talk">
      <button class="big" [class.on]="talking()" (contextmenu)="$event.preventDefault()"
        (pointerdown)="startTalk()" (pointerup)="stopTalk()" (pointerleave)="stopTalk()" (pointercancel)="stopTalk()">
        <span class="ico">🎤</span>
        <span>{{ talking() ? 'Du sendest…' : 'Halten zum Sprechen' }}</span>
      </button>
    </section>

    <section class="card">
      <span class="label">Steuerung</span>
      <div class="row">
        <button [class.on]="listening()" (click)="toggleListen()">
          {{ listening() ? '🔇 Zuhören beenden' : '👂 Zuhören' }}
        </button>
        <button [class.on]="live()" (click)="toggleLive()">
          {{ live() ? '⏹ Live stoppen' : '🎥 Live ansehen' }}
        </button>
        <button (click)="screenshot()">📸 Screenshot</button>
      </div>
      <div class="row">
        <button (click)="post('/api/close-tab', 'Tab geschlossen')">❌ Tab schließen</button>
        <button (click)="post('/api/close-window', 'Programm geschlossen')">🚪 Programm schließen</button>
      </div>
      <div class="row">
        <button (click)="post('/api/mouse/freeze?seconds=' + secs, 'Maus eingefroren')">🧊 Maus einfrieren</button>
        <span class="field"><input type="number" min="0" [value]="secs" (input)="secs = +$any($event.target).value"> Sek.</span>
        <button (click)="post('/api/mouse/unfreeze', 'Maus frei')">🔥 Freigeben</button>
      </div>
    </section>

    <section class="card">
      <span class="label">Fliegen</span>
      <div class="row">
        <button (click)="flies('/api/flies/spawn')">🪰 Fliege spawnen</button>
        <button (click)="flies('/api/flies/kill-all')">🧹 Alle killen</button>
      </div>
    </section>

    <section class="card">
      <span class="label">Hack & Nachrichten</span>
      <div class="row">
        <button class="hack" (click)="post('/api/fake-hack?count=' + hackCount, 'Fake-Hack läuft (' + hackCount + ' Fenster)')">👾 Fake-Hack starten</button>
        <span class="field"><input type="number" min="1" max="6" [value]="hackCount" (input)="hackCount = +$any($event.target).value"> Fenster</span>
      </div>
      <div class="row">
        <input class="search" type="text" placeholder="Nachricht an den PC…" [value]="hackMsg"
          (input)="hackMsg = $any($event.target).value" (keydown.enter)="sendMessage()">
        <button class="primary" (click)="sendMessage()">📨 Senden</button>
      </div>
    </section>

    <section class="card">
      <span class="label">Bosskampf (echt!)</span>
      <div class="row">
        <button (click)="post('/api/boss-start?level=LEICHT', 'Bosskampf gestartet: Leicht')">🟢 Leicht</button>
        <button (click)="post('/api/boss-start?level=MITTEL', 'Bosskampf gestartet: Mittel')">🟡 Mittel</button>
        <button (click)="post('/api/boss-start?level=SCHWER', 'Bosskampf gestartet: Schwer')">🟠 Schwer</button>
        <button class="hack" (click)="post('/api/boss-start?level=EXTREM', 'Bosskampf gestartet: EXTREM')">🔴 Extrem</button>
      </div>
      <div class="row">
        <button (click)="post('/api/boss-stop', 'Bosskampf abgebrochen')">🛑 Abbrechen</button>
      </div>
      <span class="hint">Super-Attacke = Alt+F4, Niederlage = echtes Herunterfahren. Höhere Stufe = öfter/härter.</span>
    </section>

    <section class="card">
      <span class="label">Sans Fight (echt!)</span>
      <div class="row">
        <button class="hack" (click)="post('/api/sans-start', 'Sans Fight gestartet')">💀 Sans Fight starten</button>
        <button (click)="post('/api/sans-stop', 'Sans Fight abgebrochen')">🛑 Abbrechen</button>
      </div>
      <span class="hint">Vollbild, nicht wegklickbar (Alt+F4/Alt+Tab/Win geblockt). Tod = echtes Herunterfahren.</span>
    </section>

    <section class="card">
      <span class="label">Streiche & Lautstärke</span>
      <div class="row">
        <button (click)="post('/api/fake-shutdown', 'Fake-Herunterfahren läuft (10 s)')">💀 Fake-Herunterfahren</button>
      </div>
      <div class="row">
        <button (click)="post('/api/volume?action=down', 'Leiser')">🔉 Leiser</button>
        <button (click)="post('/api/volume?action=up', 'Lauter')">🔊 Lauter</button>
        <button (click)="post('/api/volume?action=mute', 'Stumm umgeschaltet')">🔇 Stumm</button>
      </div>
    </section>

    <section class="card">
      <span class="label">YouTube</span>
      <div class="row">
        <input class="search" type="search" placeholder="Video suchen…" [value]="query"
          (input)="query = $any($event.target).value" (keydown.enter)="search()">
        <button class="primary" (click)="search()">🔎 Suchen</button>
        <button (click)="post('/api/youtube/stop', 'Wiedergabe gestoppt')">⏹ Stop</button>
      </div>
    </section>
    @if (selected(); as v) {
      <section class="chosen">
        <img [src]="v.thumb" alt="">
        <div class="meta">
          <div class="t">{{ v.title }}</div>
          <div class="c">{{ v.channel }}</div>
          <div class="modes">
            <button (click)="play(v, true)">📺 Mit Bild (alle Bildschirme)</button>
            <button (click)="play(v, false)">🔊 Nur Ton (versteckt)</button>
            <button class="ghost" (click)="selected.set(null)">Abbrechen</button>
          </div>
        </div>
      </section>
    }
    <section class="results">
      @for (v of videos(); track v.id) {
        <button class="vid" [class.on]="selected()?.id === v.id" (click)="selected.set(v)">
          <img [src]="v.thumb" alt="">
          <span class="meta">
            <span class="t">{{ v.title }}</span>
            <span class="c">{{ v.channel }}{{ v.length ? ' · ' + v.length : '' }}</span>
          </span>
        </button>
      }
    </section>
    @if (live()) {
      <section class="card live-wrap">
        <div class="row" style="justify-content: space-between">
          <span class="label" style="margin:0">Live-Bild vom Server</span>
          <button class="ghost" (click)="liveZoom.set(true)">⛶ Groß</button>
        </div>
        <img class="live-view" [src]="liveSrc()" alt="Live-Bild" (click)="liveZoom.set(true)">
      </section>
    }
    @if (liveZoom() && live()) {
      <div class="overlay" (click)="liveZoom.set(false)">
        <img [src]="liveSrc()" alt="Live-Bild groß">
      </div>
    }
    @if (shot()) { <img [src]="shot()!" alt="Screenshot" class="thumb" (click)="zoom.set(true)"> }
    @if (zoom() && shot()) {
      <div class="overlay" (click)="zoom.set(false)">
        <img [src]="shot()!" alt="Screenshot groß">
      </div>
    }
    <footer>
      <span>Version: {{ version() }}</span>
      @if (me()) { <span>· {{ me()!.username }}</span> }
      @if (link()) { <a [href]="link()" target="_blank" rel="noopener">aktueller Link</a> }
      <button class="ghost" (click)="update()">⬆️ Auf neueste Version aktualisieren</button>
      <button class="ghost" (click)="logout()">🚪 Abmelden</button>
    </footer>
    }
  `,
})
export class App implements OnInit {
  videos = signal<Video[]>([]);
  selected = signal<Video | null>(null);
  query = '';
  shot = signal<string | null>(null);
  live = signal(false);
  liveSrc = signal('');
  liveZoom = signal(false);
  zoom = signal(false);
  status = signal('Bereit');
  version = signal('…');
  link = signal('');
  authed = signal(false);
  ready = signal(false);
  me = signal<{ username: string; role: string } | null>(null);
  off = signal(false);
  loginUser = '';
  loginPass = '';
  loginErr = signal('');
  talking = signal(false);
  listening = signal(false);
  secs = 10;
  hackCount = 1;
  hackMsg = '';
  enc = encodeURIComponent;
  private ws?: WebSocket;
  private ctx?: AudioContext;
  private stream?: MediaStream;
  private proc?: ScriptProcessorNode;
  private micWs?: WebSocket;
  private micCtx?: AudioContext;
  private micTime = 0;

  async ngOnInit() {
    try {
      const r = await fetch('/api/session');
      if (r.ok) { const b = await r.json(); this.me.set(b); this.off.set(b.off === true); this.authed.set(true); this.loadInfo(); }
    } catch {}
    this.ready.set(true);
    // Soll-Zustand (an/aus) im Hintergrund nachziehen, damit das Banner ohne Klick erscheint/verschwindet
    setInterval(() => this.refreshState(), 15000);
  }

  private async refreshState() {
    if (!this.authed()) return;
    try {
      const r = await fetch('/api/session');
      if (r.status === 401) { this.authed.set(false); this.me.set(null); return; }
      if (r.ok) { const b = await r.json(); this.off.set(b.off === true); }
    } catch {}
  }

  private async loadInfo() {
    try { this.version.set((await (await fetch('/api/version')).text()) || 'dev'); } catch {}
    try { this.link.set((await (await fetch('/api/link')).text()).trim()); } catch {}
  }

  async login() {
    this.loginErr.set('');
    try {
      const r = await fetch('/api/login', {
        method: 'POST', headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ username: this.loginUser, password: this.loginPass }),
      });
      if (r.ok) { const b = await r.json(); this.me.set(b); this.off.set(b.off === true); this.authed.set(true); this.loginPass = ''; this.loadInfo(); }
      else { this.loginErr.set('Benutzername oder Passwort falsch.'); }
    } catch { this.loginErr.set('Server nicht erreichbar.'); }
  }

  async logout() {
    try { await fetch('/api/logout', { method: 'POST' }); } catch {}
    this.authed.set(false);
    this.me.set(null);
  }

  /** Bei 401 (Session abgelaufen) zurueck zur Anmeldung. Liefert true, wenn abgewiesen. */
  private gate(status: number): boolean {
    if (status === 401) { this.authed.set(false); this.me.set(null); this.status.set('Bitte neu anmelden'); return true; }
    if (status === 503) { this.off.set(true); this.status.set('TheoHak ist zentral ausgeschaltet'); return true; }
    if (status === 200) this.off.set(false);
    return false;
  }

  async update() {
    if (!confirm('Server aktualisiert sich und startet neu. Für ein paar Sekunden ist die Seite weg. Fortfahren?')) return;
    await this.post('/api/update', 'Update läuft – Server startet neu…');
  }

  async search() {
    const q = this.query.trim();
    if (!q) return;
    this.status.set('Suche…');
    try {
      const r = await fetch('/api/youtube/search?q=' + encodeURIComponent(q));
      if (this.gate(r.status)) return;
      if (!r.ok) { this.status.set('Suche fehlgeschlagen (' + r.status + ')'); return; }
      const list = (await r.json()) as Video[];
      this.videos.set(list);
      this.selected.set(null);
      this.status.set(list.length ? list.length + ' Treffer' : 'Keine Treffer');
    } catch { this.status.set('Server nicht erreichbar'); }
  }

  async play(v: Video, video: boolean) {
    await this.post('/api/youtube/play?id=' + v.id + '&video=' + video,
      v.title + (video ? ' läuft (Vollbild)' : ' läuft (nur Ton)'));
    this.selected.set(null);
  }

  async sendMessage() {
    const t = this.hackMsg.trim();
    if (!t) return;
    await this.post('/api/hack-message?text=' + encodeURIComponent(t), 'Nachricht gesendet');
    this.hackMsg = '';
  }

  async post(url: string, msg: string) {
    try { const r = await fetch(url, { method: 'POST' }); if (this.gate(r.status)) return; this.status.set(r.ok ? msg : 'Fehler ' + r.status); }
    catch { this.status.set('Server nicht erreichbar'); }
  }

  async flies(url: string) {
    try {
      const r = await fetch(url, { method: 'POST' });
      if (this.gate(r.status)) return;
      if (!r.ok) { this.status.set('Fehler ' + r.status); return; }
      const c = await r.json() as { flies: number; eggs: number; max: number };
      this.status.set(`🪰 ${c.flies} Fliegen · 🥚 ${c.eggs} Eier` + (c.flies + c.eggs >= c.max ? ' (Maximum)' : ''));
    } catch { this.status.set('Server nicht erreichbar'); }
  }

  async toggleLive() {
    if (this.live()) {
      this.live.set(false);
      this.liveZoom.set(false);
      this.liveSrc.set(''); // stoppt den laufenden Stream
      this.status.set('Live beendet');
      return;
    }
    this.liveSrc.set('/api/screen-stream?t=' + Date.now());
    this.live.set(true);
    this.status.set('Live…');
  }

  async screenshot() {
    try {
      const r = await fetch('/api/screenshot?' + Date.now());
      if (this.gate(r.status)) return;
      const old = this.shot();
      if (old) URL.revokeObjectURL(old);
      this.shot.set(URL.createObjectURL(await r.blob()));
      this.status.set('Screenshot aktualisiert');
    } catch { this.status.set('Screenshot fehlgeschlagen'); }
  }

  async startTalk() {
    if (this.talking()) return;
    this.talking.set(true);
    try {
      this.stream = await navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: true, noiseSuppression: true } });
      if (!this.talking()) { this.cleanup(); return; } // schon losgelassen
      const ctx = (this.ctx = new AudioContext());
      const ws = (this.ws = new WebSocket(`${location.protocol === 'https:' ? 'wss' : 'ws'}://${location.host}/ws/audio`));
      ws.onopen = () => ws.send('rate:' + ctx.sampleRate);
      const proc = (this.proc = ctx.createScriptProcessor(2048, 1, 1));
      proc.onaudioprocess = ev => {
        if (ws.readyState !== WebSocket.OPEN) return;
        const f = ev.inputBuffer.getChannelData(0);
        const i16 = new Int16Array(f.length);
        for (let i = 0; i < f.length; i++) {
          const v = Math.max(-1, Math.min(1, f[i]));
          i16[i] = v < 0 ? v * 0x8000 : v * 0x7fff;
        }
        ws.send(i16.buffer);
      };
      ctx.createMediaStreamSource(this.stream).connect(proc);
      proc.connect(ctx.destination); // Output bleibt leer (stumm), wird aber für den Prozessor benötigt
    } catch {
      this.talking.set(false);
      this.status.set('Mikro nicht verfügbar (HTTPS und Erlaubnis nötig)');
      this.cleanup();
    }
  }

  stopTalk() {
    if (!this.talking()) return;
    this.talking.set(false);
    this.cleanup();
  }

  toggleListen() {
    if (this.listening()) { this.stopListen(); return; }
    this.listening.set(true);
    try {
      const ctx = (this.micCtx = new AudioContext());
      ctx.resume();
      this.micTime = 0;
      let rate = 44100;
      const ws = (this.micWs = new WebSocket(`${location.protocol === 'https:' ? 'wss' : 'ws'}://${location.host}/ws/mic`));
      ws.binaryType = 'arraybuffer';
      ws.onmessage = ev => {
        if (typeof ev.data === 'string') {
          if (ev.data.startsWith('rate:')) rate = +ev.data.slice(5);
          return;
        }
        const i16 = new Int16Array(ev.data as ArrayBuffer);
        const buf = ctx.createBuffer(1, i16.length, rate);
        const ch = buf.getChannelData(0);
        for (let i = 0; i < i16.length; i++) ch[i] = i16[i] / 0x8000;
        const src = ctx.createBufferSource();
        src.buffer = buf;
        src.connect(ctx.destination);
        const now = ctx.currentTime;
        if (this.micTime < now) this.micTime = now + 0.05; // kleiner Puffer gegen Ruckeln
        src.start(this.micTime);
        this.micTime += buf.duration;
      };
      ws.onclose = () => { if (this.listening()) this.stopListen(); };
      ws.onerror = () => this.status.set('Zuhören fehlgeschlagen');
      this.status.set('Zuhören…');
    } catch {
      this.listening.set(false);
      this.status.set('Zuhören fehlgeschlagen');
    }
  }

  private stopListen() {
    this.listening.set(false);
    this.micWs?.close();
    this.micCtx?.close();
    this.micWs = this.micCtx = undefined;
  }

  private cleanup() {
    this.proc?.disconnect();
    this.stream?.getTracks().forEach(t => t.stop());
    this.ctx?.close();
    this.ws?.close();
    this.proc = this.stream = this.ctx = this.ws = undefined;
  }
}
