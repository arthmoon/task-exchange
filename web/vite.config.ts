import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// В разработке запросы к API уходят на локально запущенное приложение.
export default defineConfig({
  plugins: [react()],
  server: { proxy: { "/api": "http://localhost:8080" } },
});
