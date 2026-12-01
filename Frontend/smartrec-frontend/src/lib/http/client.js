import axios from "axios";
import { envConfig } from "../../config/env.js";

// Lấy từ cấu hình môi trường tập trung (src/config/env.js)
export const API_BASE = envConfig.apiBaseUrl;

export const api = axios.create({
  baseURL: API_BASE,
  timeout: envConfig.apiTimeoutMs,
  withCredentials: true,
  headers: { Accept: "application/json" },
});

export const storageClient = axios.create({
  timeout: 0, // Không timeout để hỗ trợ file lớn
  withCredentials: false,
});
