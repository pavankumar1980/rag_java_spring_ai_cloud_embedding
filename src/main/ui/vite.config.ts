import react from "@vitejs/plugin-react";
import { defineConfig } from "vite";

// UI lives at src/main/ui/  ->  build into src/main/resources/static
// From src/main/ui/ -> ../resources/static
export default defineConfig({
  plugins: [react()],
  base: "./",
  build: {
    outDir: "../resources/static",
    emptyOutDir: true,
  },
});
