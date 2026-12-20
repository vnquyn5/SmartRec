import React from "react";
import { useTheme } from "../../context/ThemeContext.jsx";

function SunIcon() {
  return (
    <svg
      width="15"
      height="15"
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="2.1"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      <circle cx="12" cy="12" r="4.5" fill="currentColor" fillOpacity="0.22" />
      <line x1="12" y1="2.5" x2="12" y2="5" />
      <line x1="12" y1="19" x2="12" y2="21.5" />
      <line x1="4.93" y1="4.93" x2="6.7" y2="6.7" />
      <line x1="17.3" y1="17.3" x2="19.07" y2="19.07" />
      <line x1="2.5" y1="12" x2="5" y2="12" />
      <line x1="19" y1="12" x2="21.5" y2="12" />
      <line x1="4.93" y1="19.07" x2="6.7" y2="17.3" />
      <line x1="17.3" y1="6.7" x2="19.07" y2="4.93" />
    </svg>
  );
}

function MoonIcon() {
  return (
    <svg
      width="14"
      height="14"
      viewBox="0 0 24 24"
      fill="currentColor"
      aria-hidden="true"
    >
      <path d="M21 12.79A9 9 0 1 1 11.21 3a7 7 0 0 0 9.79 9.79Z" />
    </svg>
  );
}

export default function ThemeToggle({ compact = false, className = "" }) {
  const { theme, setTheme } = useTheme();
  const isLight = theme === "light";
  const isDark = theme === "dark";

  return (
    <div
      className={`sr-theme-toggle${compact ? " sr-theme-toggle--compact" : ""}${className ? ` ${className}` : ""}`}
      role="group"
      aria-label="Chuyển đổi chế độ sáng tối"
    >
      <button
        type="button"
        className={`sr-theme-btn sr-theme-btn--sun${isLight ? " is-active" : ""}`}
        onClick={() => setTheme("light")}
        aria-pressed={isLight}
        aria-label="Chế độ sáng"
        title="Chế độ sáng (Light Mode)"
      >
        <SunIcon />
      </button>
      <button
        type="button"
        className={`sr-theme-btn sr-theme-btn--moon${isDark ? " is-active" : ""}`}
        onClick={() => setTheme("dark")}
        aria-pressed={isDark}
        aria-label="Chế độ tối"
        title="Chế độ tối (Dark Mode)"
      >
        <MoonIcon />
      </button>
    </div>
  );
}

