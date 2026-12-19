"use client";

import { useEffect, useRef, useState } from "react";

const REPO_URL = "https://github.com/abukiw86-oss/MsgRelay";
const RELEASES_URL = `${REPO_URL}/releases`;
const ISSUES_URL = `${REPO_URL}/issues`;
const STARS_URL = `${REPO_URL}/stargazers`;

/**
 * Landing page. `release` and `repo` are fetched server-side in
 * app/page.jsx and passed down — no client-side GitHub calls.
 * release: { tag, url, assetName, page, publishedAt } | null
 * repo:    { stars, forks, openIssues, url } | null
 */
export default function Landing({ release, repo }) {
  const [scrolled, setScrolled] = useState(false);
  const [menuOpen, setMenuOpen] = useState(false);
  const [stars, setStars] = useState(null);
  const mainRef = useRef(null);

  /* ── nav shadow after scrolling ───────────────────────────── */
  useEffect(() => {
    const onScroll = () => setScrolled(window.scrollY > 12);
    onScroll();
    window.addEventListener("scroll", onScroll, { passive: true });
    return () => window.removeEventListener("scroll", onScroll);
  }, []);

  /* ── scroll-reveal for every .reveal block ────────────────── */
  useEffect(() => {
    const nodes = document.querySelectorAll(".reveal");
    if (!("IntersectionObserver" in window)) {
      nodes.forEach((n) => n.classList.add("visible"));
      return;
    }
    const io = new IntersectionObserver(
      (entries) => {
        entries.forEach((e) => {
          if (e.isIntersecting) {
            e.target.classList.add("visible");
            io.unobserve(e.target);
          }
        });
      },
      { threshold: 0.12, rootMargin: "0px 0px -40px 0px" }
    );
    nodes.forEach((n) => io.observe(n));
    return () => io.disconnect();
  }, []);

  /* ── count-up animation for hero stats ────────────────────── */
  useEffect(() => {
    const nodes = document.querySelectorAll(".hero-stats strong");
    if (!("IntersectionObserver" in window)) return;
    const animate = (el) => {
      const raw = el.textContent.trim();
      const num = parseFloat(raw.replace(/[^\d.]/g, ""));
      if (!Number.isFinite(num) || num === 0) return;
      const match = raw.match(/^([^\d]*)(\d+(?:\.\d+)?)(.*)$/);
      if (!match) return;
      const [, prefix, digits, suffix] = match;
      const decimals = digits.includes(".") ? digits.split(".")[1].length : 0;
      const dur = 900;
      const t0 = performance.now();
      const tick = (now) => {
        const p = Math.min((now - t0) / dur, 1);
        const eased = 1 - Math.pow(1 - p, 3);
        el.textContent = prefix + (num * eased).toFixed(decimals) + suffix;
        if (p < 1) requestAnimationFrame(tick);
        else el.textContent = raw;
      };
      requestAnimationFrame(tick);
    };
    const io = new IntersectionObserver(
      (entries) =>
        entries.forEach((e) => {
          if (e.isIntersecting) {
            animate(e.target);
            io.unobserve(e.target);
          }
        }),
      { threshold: 0.6 }
    );
    nodes.forEach((n) => io.observe(n));
    return () => io.disconnect();
  }, []);

  /* ── star count comes from the server fetch ───────────────── */
  useEffect(() => {
    if (repo && typeof repo.stars === "number") setStars(repo.stars);
  }, [repo]);

  const prettyStars = stars === null ? "…" : stars.toLocaleString();

  /* ── download button targets ──────────────────────────────── */
  const downloadHref = release?.url || RELEASES_URL;
  const downloadLabel = release
    ? release.assetName
      ? `Download ${release.assetName}`
      : `Download ${release.tag}`
    : "Releases coming soon";
  const heroLabel = release ? `Download ${release.tag || "latest APK"}` : "Releases coming soon";

  const releaseDate = release?.publishedAt
    ? new Date(release.publishedAt).toLocaleDateString(undefined, {
        year: "numeric",
        month: "short",
        day: "numeric",
      })
    : null;

  const closeMenu = () => setMenuOpen(false);

  return (
    <>
      {/* ══════════════ nav ══════════════ */}
      <header className={`nav${scrolled ? " scrolled" : ""}`}>
        <a className="nav-brand" href="#top" onClick={closeMenu}>
          {/* eslint-disable-next-line @next/next/no-img-element */}
          <img src="/logo.png" alt="Message on Telegram logo" className="nav-logo" />
          <span>Message&nbsp;on&nbsp;Telegram</span>
        </a>
        <nav className={`nav-links${menuOpen ? " open" : ""}`} id="navLinks">
          <a href="#features" onClick={closeMenu}>Features</a>
          <a href="#how" onClick={closeMenu}>How it works</a>
          <a href="#screens" onClick={closeMenu}>Screens</a>
          <a href="#download" onClick={closeMenu}>Download</a>
          <a href="#collab" onClick={closeMenu}>Collaborate</a>
        </nav>
        <div className="nav-actions">
          <a className="btn btn-star" href={STARS_URL} target="_blank" rel="noopener">
            <span className="star-ico">★</span> Star <span className="star-count">{prettyStars}</span>
          </a>
          <button
            className={`nav-burger${menuOpen ? " open" : ""}`}
            onClick={() => setMenuOpen((v) => !v)}
            aria-label="Toggle menu"
            aria-expanded={menuOpen}
          >
            <span /><span /><span />
          </button>
        </div>
      </header>

      <main id="top" ref={mainRef}>
        {/* ══════════════ hero ══════════════ */}
        <section className="hero">
          <div className="hero-copy reveal">
            <div className="pill">
              <span className="pill-dot" />
              Open source · zero-storage · Android
            </div>
            <h1>
              Your SMS &amp; OTPs,
              <br />
              <span className="grad-text">straight to Telegram.</span>
            </h1>
            <p className="lede">
              <strong>Message on Telegram</strong> watches your phone&apos;s inbox and
              pushes every incoming message — verification codes, bank alerts, texts —
              into a private Telegram chat the moment they arrive. No cloud storage, no
              data brokers: the only parties in the loop are <em>your phone</em> and{" "}
              <em>Telegram</em>.
            </p>

            <div className="hero-cta">
              <a className="btn btn-primary btn-lg" href={downloadHref} target={release ? "_blank" : undefined} rel="noopener">
                <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                  <path d="M12 3v12m0 0l-4.5-4.5M12 15l4.5-4.5" />
                  <path d="M4 17v2a2 2 0 002 2h12a2 2 0 002-2v-2" />
                </svg>
                {heroLabel}
              </a>
              <a className="btn btn-ghost btn-lg" href={STARS_URL} target="_blank" rel="noopener">
                <span className="star-ico">★</span> Star on GitHub
              </a>
            </div>

            <ul className="hero-stats" aria-label="Project highlights">
              <li><strong>0</strong><span>bytes of message storage</span></li>
              <li><strong>2</strong><span>ways to connect your bot</span></li>
              <li><strong>&lt;1s</strong><span>flush after network returns</span></li>
            </ul>
          </div>

          {/* floating phone mockup */}
          <div className="hero-visual reveal delay-2" aria-hidden="true">
            <div className="phone">
              <div className="phone-notch" />
              <div className="phone-screen">
                <div className="chat-head">
                  {/* eslint-disable-next-line @next/next/no-img-element */}
                  <img src="/logo.png" alt="" />
                  <div>
                    <b>Message On telegram</b>
                    <small>bot</small>
                  </div>
                </div>
                <div className="chat-body">
                  <div className="bubble in msg-1">👋 Welcome, Abuki!</div>
                  <div className="bubble in msg-2">
                    📩 <b>New SMS · SIM 1</b>
                    <br />
                    From: +251 9•• ••6856
                    <br />
                    <span className="otp">482913</span>
                  </div>
                  <div className="bubble in msg-3">
                    🔐 Your OTP code is <b>482913</b>
                    <br />
                    <small>expires in 5 min</small>
                  </div>
                  <div className="bubble out msg-4">copied ✓</div>
                </div>
                <div className="chat-input">Message</div>
              </div>
            </div>
            <div className="float-chip chip-1">⚡ real-time relay</div>
            <div className="float-chip chip-2">🔒 AES-256 sealed</div>
            <div className="float-chip chip-3">📴 offline queue</div>
          </div>
        </section>

        {/* ══════════════ features ══════════════ */}
        <section className="section" id="features">
          <div className="section-head reveal">
            <span className="eyebrow">Features</span>
            <h2>Everything a relay should be</h2>
            <p>Two connection modes, one honest pipeline — built so nothing is ever lost, duplicated, or stored.</p>
          </div>

          <div className="cards">
            <article className="card reveal">
              <div className="card-ico">🤝</div>
              <h3>Dual-mode pairing</h3>
              <p>Connect with our shared bot in ~30 seconds (just a 6-digit code — no BotFather), or bring your own bot for a fully serverless, direct-to-Telegram path.</p>
            </article>
            <article className="card reveal delay-1">
              <div className="card-ico">🗄️</div>
              <h3>Zero-storage privacy</h3>
              <p>The shared-bot server relays SMS straight to Telegram and <em>never writes a body to disk</em>. In own-bot mode no server exists at all — your phone talks directly to Telegram.</p>
            </article>
            <article className="card reveal delay-2">
              <div className="card-ico">🔑</div>
              <h3>Secrets sealed on-device</h3>
              <p>Device tokens and bot tokens are encrypted with AES-256-GCM behind an Android Keystore key. Never plaintext, never in the APK, never on a server.</p>
            </article>
            <article className="card reveal">
              <div className="card-ico">⚡</div>
              <h3>Sub-second sync</h3>
              <p>Zero-loss SQLite queue, atomic row claims (no duplicate sends), a 15-second retry loop, and a network callback that flushes &lt;1s after connectivity returns.</p>
            </article>
            <article className="card reveal delay-1">
              <div className="card-ico">🔐</div>
              <h3>Smart OTP extraction</h3>
              <p>Verification codes are detected and surfaced as a distinct tap-to-copy block in Telegram — with SIM 1 / SIM 2 tagging and dual-SIM detection.</p>
            </article>
            <article className="card reveal delay-2">
              <div className="card-ico">📊</div>
              <h3>Honest dashboard</h3>
              <p>Live relayed/unrelayed counts, searchable message log, pause forwarding, clear history, unpair — plus <code>/status</code> &amp; <code>/unpair</code> right inside Telegram.</p>
            </article>
          </div>
        </section>

        {/* ══════════════ how it works ══════════════ */}
        <section className="section section-alt" id="how">
          <div className="section-head reveal">
            <span className="eyebrow">How it works</span>
            <h2>Live in three steps</h2>
            <p>Pick the path that fits you — the rest of the app is identical.</p>
          </div>

          <div className="steps">
            <div className="step reveal">
              <div className="step-num">1</div>
              <h3>Connect</h3>
              <p>Open our bot, send <code>/start</code>, paste the 6-digit code — <em>or</em> paste your own BotFather token and confirm with <code>/start &lt;code&gt;</code>.</p>
            </div>
            <div className="step-arrow reveal" aria-hidden="true">→</div>
            <div className="step reveal delay-1">
              <div className="step-num">2</div>
              <h3>Relay</h3>
              <p>Every incoming SMS is queued, claimed atomically, and forwarded to your chat in real time — even after offline periods.</p>
            </div>
            <div className="step-arrow reveal delay-1" aria-hidden="true">→</div>
            <div className="step reveal delay-2">
              <div className="step-num">3</div>
              <h3>Control</h3>
              <p>Watch counts on the dashboard, search your log, pause or unpair anytime — from the app or straight from Telegram.</p>
            </div>
          </div>

          <div className="mode-table reveal">
            <div className="mode-col">
              <h4>🌐 Shared bot <span className="tag tag-rec">recommended</span></h4>
              <ul>
                <li>Pair in ~30 seconds, no BotFather</li>
                <li>Server relays with <b>zero storage</b></li>
                <li>Perfect for non-technical users</li>
              </ul>
            </div>
            <div className="mode-col">
              <h4>🤖 My own bot <span className="tag">advanced</span></h4>
              <ul>
                <li>Fully serverless — direct TLS to Telegram</li>
                <li>Your token, sealed in the Keystore</li>
                <li>For privacy purists &amp; self-hosters</li>
              </ul>
            </div>
          </div>
        </section>

        {/* ══════════════ screenshots ══════════════ */}
        <section className="section" id="screens">
          <div className="section-head reveal">
            <span className="eyebrow">Screens</span>
            <h2>A look inside</h2>
            <p>From pairing to live relay to the dashboard — every screen, straight from the app.</p>
          </div>

          <div className="shots">
            <figure className="shot reveal">
              {/* eslint-disable-next-line @next/next/no-img-element */}
              <img src="/screenshots/connect.png" alt="Choose how to connect: shared bot or your own bot" loading="lazy" />
              <figcaption>Choose how to connect</figcaption>
            </figure>
            <figure className="shot reveal delay-1">
              {/* eslint-disable-next-line @next/next/no-img-element */}
              <img src="/screenshots/token.png" alt="Link your own bot by pasting its token" loading="lazy" />
              <figcaption>Bring your own bot</figcaption>
            </figure>
            <figure className="shot reveal delay-2">
              {/* eslint-disable-next-line @next/next/no-img-element */}
              <img src="/screenshots/bot-intro.png" alt="The shared bot introduces itself in Telegram" loading="lazy" />
              <figcaption>Meet the shared bot</figcaption>
            </figure>
            <figure className="shot reveal">
              {/* eslint-disable-next-line @next/next/no-img-element */}
              <img src="/screenshots/pairing.png" alt="Pairing with a 6-digit code inside Telegram" loading="lazy" />
              <figcaption>6-digit pairing in chat</figcaption>
            </figure>
            <figure className="shot reveal delay-1">
              {/* eslint-disable-next-line @next/next/no-img-element */}
              <img src="/screenshots/relay.png" alt="Live SMS relay arriving in Telegram" loading="lazy" />
              <figcaption>Live SMS &amp; OTP relay</figcaption>
            </figure>
            <figure className="shot reveal delay-2">
              {/* eslint-disable-next-line @next/next/no-img-element */}
              <img src="/screenshots/dashboard.png" alt="Dashboard with relayed stats, search and tabs" loading="lazy" />
              <figcaption>Dashboard &amp; message log</figcaption>
            </figure>
          </div>
        </section>

        {/* ══════════════ download ══════════════ */}
        <section className="section section-alt" id="download">
          <div className="download-box reveal">
            <div className="download-copy">
              <span className="eyebrow">Download</span>
              <h2>Get the latest release</h2>
              <p>
                {release
                  ? "Signed APK, straight from GitHub Releases — the button below always points at the newest build."
                  : "The first signed APK is on its way. Star the repo to get notified the moment it lands on GitHub Releases."}
              </p>
              {release && (
                <div className="release-meta">
                  <span className="tag tag-ver">{release.tag}</span>
                  {releaseDate && <span>released {releaseDate}</span>}
                </div>
              )}
            </div>
            <div className="download-actions">
              <a className="btn btn-primary btn-xl" href={downloadHref} target={release ? "_blank" : undefined} rel="noopener">
                <svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                  <path d="M12 3v12m0 0l-4.5-4.5M12 15l4.5-4.5" />
                  <path d="M4 17v2a2 2 0 002 2h12a2 2 0 002-2v-2" />
                </svg>
                {downloadLabel}
              </a>
              <a className="btn btn-ghost" href={RELEASES_URL} target="_blank" rel="noopener">
                All releases →
              </a>
              <small className="download-hint">
                {release?.assetName
                  ? `${release.assetName} · Android 8.0+ · sideload the APK and allow “install from unknown sources”.`
                  : "Android 8.0+ · sideload the APK and allow “install from unknown sources”."}
              </small>
            </div>
          </div>
        </section>

        {/* ══════════════ star / issues ══════════════ */}
        <section className="section" id="star-issues">
          <div className="cta-row">
            <article className="cta-card reveal">
              <div className="cta-ico star-pop">★</div>
              <h3>Like the project?</h3>
              <p>
                MsgRelay is a <b>public repository</b> — a star costs nothing and helps
                others find it. Current count: <b>{prettyStars}</b>.
              </p>
              <a className="btn btn-primary" href={STARS_URL} target="_blank" rel="noopener">
                <span className="star-ico">★</span> Star the repo
              </a>
            </article>
            <article className="cta-card reveal delay-1">
              <div className="cta-ico">🐛</div>
              <h3>Found a problem?</h3>
              <p>Everything is tracked on GitHub Issues — pairing bugs, relay delays, OEM battery killers, feature ideas. Open one and I&apos;ll get on it.</p>
              <a className="btn btn-ghost" href={ISSUES_URL} target="_blank" rel="noopener">
                Report an issue →
              </a>
            </article>
          </div>
        </section>

        {/* ══════════════ collaboration ══════════════ */}
        <section className="section section-alt" id="collab">
          <div className="collab reveal">
            <span className="eyebrow">Collaboration</span>
            <h2>Open for collaboration</h2>
            <p>
              I&apos;m always open to collaborating — whether you want to fix a bug, add a
              feature, improve the docs, or integrate MsgRelay into something bigger. Fork
              the repo, open a pull request, or just start a conversation in{" "}
              <a href={ISSUES_URL} target="_blank" rel="noopener">Issues</a>. Every
              contribution — typo fixes included — is welcome and reviewed with care.
            </p>
            <div className="collab-actions">
              <a className="btn btn-primary btn-lg" href={REPO_URL} target="_blank" rel="noopener">
                <svg viewBox="0 0 24 24" width="20" height="20" fill="currentColor" aria-hidden="true">
                  <path d="M12 2C6.48 2 2 6.58 2 12.23c0 4.51 2.87 8.34 6.84 9.69.5.1.68-.22.68-.49 0-.24-.01-.88-.01-1.72-2.78.62-3.37-1.37-3.37-1.37-.45-1.19-1.11-1.5-1.11-1.5-.91-.64.07-.62.07-.62 1 .07 1.53 1.06 1.53 1.06.89 1.56 2.34 1.11 2.91.85.09-.66.35-1.11.63-1.37-2.22-.26-4.56-1.14-4.56-5.06 0-1.12.39-2.03 1.03-2.75-.1-.26-.45-1.3.1-2.71 0 0 .84-.28 2.75 1.05A9.3 9.3 0 0112 6.93c.85 0 1.71.12 2.51.34 1.91-1.33 2.75-1.05 2.75-1.05.55 1.41.2 2.45.1 2.71.64.72 1.03 1.63 1.03 2.75 0 3.93-2.34 4.79-4.57 5.05.36.32.68.94.68 1.9 0 1.37-.01 2.47-.01 2.81 0 .27.18.6.69.49A10.24 10.24 0 0022 12.23C22 6.58 17.52 2 12 2z" />
                </svg>
                View on GitHub
              </a>
              <a className="btn btn-ghost btn-lg" href={`${ISSUES_URL}/new`} target="_blank" rel="noopener">
                Open an issue
              </a>
              <a className="btn btn-ghost btn-lg" href={`${REPO_URL}/forks`} target="_blank" rel="noopener">
                Fork &amp; contribute
              </a>
            </div>
          </div>
        </section>
      </main>

      {/* ══════════════ footer ══════════════ */}
      <footer className="footer">
        <div className="footer-inner">
          <div className="footer-brand">
            {/* eslint-disable-next-line @next/next/no-img-element */}
            <img src="/logo.png" alt="" />
            <div>
              <b>Message on Telegram</b>
              <small>Your messages. Your privacy. Your control.</small>
            </div>
          </div>
          <nav className="footer-links">
            <a href={REPO_URL} target="_blank" rel="noopener">Repository</a>
            <a href={RELEASES_URL} target="_blank" rel="noopener">Releases</a>
            <a href={ISSUES_URL} target="_blank" rel="noopener">Issues</a>
            <a href={STARS_URL} target="_blank" rel="noopener">Stars</a>
          </nav>
          <small className="footer-note">
            Open source · built with care · {new Date().getFullYear()}
          </small>
        </div>
      </footer>
    </>
  );
}
