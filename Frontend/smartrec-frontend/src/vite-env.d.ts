/// <reference types="vite/client" />

interface ImportMetaEnv {
  readonly VITE_APP_NAME?: string;
  readonly VITE_APP_VERSION?: string;
  readonly VITE_APP_ENV?: "development" | "staging" | "production" | string;
  readonly VITE_API_BASE_URL: string;
  readonly VITE_WS_URL?: string;
  readonly VITE_API_TIMEOUT_MS?: string;
  readonly VITE_GOOGLE_CLIENT_ID?: string;
  readonly VITE_ENABLE_DEBUG_EVENTS?: string;
}

interface ImportMeta {
  readonly env: ImportMetaEnv;
}
