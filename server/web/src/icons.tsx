import type { ReactNode } from "react";

export type IconName = "logo" | "releases" | "patches" | "config" | "apps" | "plus" | "refresh" | "logout" | "menu" | "close" | "arrowRight" | "upload" | "shield" | "sun" | "moon" | "monitor" | "chevronDown" | "github" | "copy" | "key" | "search" | "branch" | "arrowUpRight" | "check" | "box" | "activity" | "arrowUp" | "file" | "dot";
const shapes: Record<IconName, ReactNode> = {
  logo: <><path d="M12 3 3 8l9 5 9-5-9-5Z" /><path d="m3 12 9 5 9-5M3 16l9 5 9-5" /></>,
  releases: <><rect x="5" y="3" width="14" height="18" rx="2" /><path d="M9 7h6M9 11h6M9 15h3" /></>,
  patches: <path d="M13 2 4 14h7l-1 8 10-13h-7V2Z" />,
  config: <><path d="M4 6h16M4 12h16M4 18h16" /><circle cx="8" cy="6" r="2" /><circle cx="16" cy="12" r="2" /><circle cx="10" cy="18" r="2" /></>,
  apps: <><rect x="3" y="3" width="7" height="7" rx="1.5" /><rect x="14" y="3" width="7" height="7" rx="1.5" /><rect x="3" y="14" width="7" height="7" rx="1.5" /><rect x="14" y="14" width="7" height="7" rx="1.5" /></>,
  plus: <path d="M12 5v14M5 12h14" />,
  refresh: <><path d="M20 7v5h-5M4 17v-5h5" /><path d="M6.1 7a7 7 0 0 1 11.6-2L20 8M4 16l2.3 3A7 7 0 0 0 17.9 17" /></>,
  logout: <><path d="M10 4H5a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h5M14 8l4 4-4 4M8 12h13" /></>,
  menu: <path d="M4 6h16M4 12h16M4 18h16" />,
  close: <path d="m6 6 12 12M6 18 18 6" />,
  arrowRight: <path d="M4 12h16m-6-6 6 6-6 6" />,
  upload: <><path d="M12 16V3m-5 5 5-5 5 5M4 15v5a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1v-5" /></>,
  shield: <><path d="M12 3 4 6v6c0 4 4 7 8 9 4-2 8-5 8-9V6l-8-3Z" /><path d="m8 12 3 3 5-6" /></>,
  sun: <><circle cx="12" cy="12" r="4" /><path d="M12 2v2m0 16v2M2 12h2m16 0h2M5 5l1.5 1.5m11 11L19 19M5 19l1.5-1.5m11-11L19 5" /></>,
  moon: <path d="M20.8 13a8.5 8.5 0 1 1-9.9-9.8A6.5 6.5 0 0 0 20.8 13Z" />,
  monitor: <><rect x="3" y="4" width="18" height="13" rx="2" /><path d="M8 21h8m-4-4v4" /></>,
  chevronDown: <path d="m6 9 6 6 6-6" />,
  github: <><path d="M9 19c-4.3 1.3-4.3-2.2-6-2.5M15 22v-3.4c0-1 .1-1.6-.5-2.2 3.5-.4 7-1.7 7-7.5a5.8 5.8 0 0 0-1.6-4A5.4 5.4 0 0 0 19.7 1S18.4.6 15.3 2.5a14 14 0 0 0-7.6 0C4.6.6 3.3 1 3.3 1a5.4 5.4 0 0 0-.2 3.9 5.8 5.8 0 0 0-1.6 4c0 5.8 3.5 7.1 7 7.5-.5.5-.6 1.1-.5 2.2V22" /></>,
  copy: <><rect x="8" y="8" width="12" height="13" rx="2" /><path d="M16 8V4a1 1 0 0 0-1-1H4a1 1 0 0 0-1 1v11a1 1 0 0 0 1 1h4" /></>,
  key: <><circle cx="8" cy="8" r="5" /><path d="m11.5 11.5 9 9m-3-3 3-3m-6 0 3-3" /></>,
  search: <><circle cx="10.5" cy="10.5" r="6.5" /><path d="m16 16 5 5" /></>,
  branch: <><circle cx="6" cy="5" r="2" /><circle cx="6" cy="19" r="2" /><circle cx="18" cy="5" r="2" /><path d="M6 7v10m12-10v2a5 5 0 0 1-5 5H6" /></>,
  arrowUpRight: <path d="M6 18 18 6M6 6h12v12" />,
  check: <path d="m5 12 4 4L19 6" />,
  box: <><path d="m12 3 9 5v8l-9 5-9-5V8l9-5ZM3 8l9 5 9-5M12 13v8M7.5 5.5l9 5" /></>,
  activity: <path d="M3 12h4l3-8 4 16 3-8h4" />,
  arrowUp: <path d="M12 20V4m-6 6 6-6 6 6" />,
  file: <><path d="M14 3H6a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V9l-6-6Z" /><path d="M14 3v6h6M8 13h8M8 17h5" /></>,
  dot: <circle cx="12" cy="12" r="3" />,
};

export function Icon({ name, className = "" }: { name: IconName; className?: string }) {
  return <svg className={("ui-icon " + className).trim()} width="1em" height="1em" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true" focusable="false">{shapes[name]}</svg>;
}
