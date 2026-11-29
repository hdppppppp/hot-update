import { useEffect, useLayoutEffect, useState } from "react";

export type ThemePreference = "light" | "dark" | "system";
export type ResolvedTheme = "light" | "dark";
const storageKey = "hotupdate.theme";
function valid(value: unknown): value is ThemePreference { return value === "light" || value === "dark" || value === "system"; }
function storedPreference(): ThemePreference {
  try { const value = localStorage.getItem(storageKey); return valid(value) ? value : "system"; } catch { return "system"; }
}

export function useColorTheme() {
  const [preference, setPreference] = useState<ThemePreference>(storedPreference);
  const [systemDark, setSystemDark] = useState(() => matchMedia("(prefers-color-scheme: dark)").matches);
  const resolved: ResolvedTheme = preference === "system" ? systemDark ? "dark" : "light" : preference;
  useEffect(() => {
    const query = matchMedia("(prefers-color-scheme: dark)");
    const update = () => setSystemDark(query.matches);
    update(); query.addEventListener("change", update);
    const sync = (event: StorageEvent) => { if (event.key === storageKey || event.key === null) setPreference(valid(event.newValue) ? event.newValue : "system"); };
    addEventListener("storage", sync);
    return () => { query.removeEventListener("change", update); removeEventListener("storage", sync); };
  }, []);
  useLayoutEffect(() => {
    document.documentElement.dataset.theme = resolved;
    document.documentElement.style.colorScheme = resolved;
    document.querySelector('meta[name="theme-color"]')?.setAttribute("content", resolved === "dark" ? "#0b1220" : "#f4f6fa");
  }, [resolved]);
  const select = (value: ThemePreference) => {
    setPreference(value);
    try { localStorage.setItem(storageKey, value); } catch { /* 偏好存储不可用时仍可切换当前页面。 */ }
  };
  return { preference, resolved, select };
}
