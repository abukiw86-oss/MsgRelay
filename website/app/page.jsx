import Landing from "./components/Landing";

const REPO = "abukiw86-oss/MsgRelay";
const API = `https://api.github.com/repos/${REPO}`;
const REVALIDATE = 60; // seconds — GitHub answers stay fresh without hammering the API

/**
 * Latest GitHub release (or null when none is published yet).
 * `releases/latest` answers 404 until the first tag+release exists,
 * which is a valid, cacheable answer — not an error.
 */
async function getRelease() {
  try {
    const res = await fetch(`${API}/releases/latest`, {
      next: { revalidate: REVALIDATE },
      headers: { Accept: "application/vnd.github+json" },
    });
    if (!res.ok) return null;
    const data = await res.json();
    const assets = Array.isArray(data.assets) ? data.assets : [];
    const apk = assets.find((a) => /\.apk$/i.test(a.name ?? "")) ?? assets[0] ?? null;
    return {
      tag: data.tag_name ?? "",
      name: data.name ?? data.tag_name ?? "",
      url: apk?.browser_download_url ?? data.html_url ?? "",
      assetName: apk?.name ?? null,
      page: data.html_url ?? `https://github.com/${REPO}/releases`,
      publishedAt: data.published_at ?? null,
    };
  } catch {
    return null;
  }
}

/** Repo stats — star / fork / issue counts for the CTAs. */
async function getRepo() {
  try {
    const res = await fetch(API, {
      next: { revalidate: REVALIDATE },
      headers: { Accept: "application/vnd.github+json" },
    });
    if (!res.ok) return null;
    const data = await res.json();
    return {
      stars: data.stargazers_count ?? 0,
      forks: data.forks_count ?? 0,
      openIssues: data.open_issues_count ?? 0,
      url: data.html_url ?? `https://github.com/${REPO}`,
    };
  } catch {
    return null;
  }
}

export const revalidate = 60;

export default async function HomePage() {
  const [release, repo] = await Promise.all([getRelease(), getRepo()]);
  return <Landing release={release} repo={repo} />;
}
