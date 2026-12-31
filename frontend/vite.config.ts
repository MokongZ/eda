import { defineConfig } from 'vite';
import vue from '@vitejs/plugin-vue';

// Strict output contract aligned with ApiAuthenticationFilter allowlist:
//   /console/index.html, /console/app.js, /console/app.css
// No code-split chunks or inline styles so CSP `default-src 'none'; script-src 'self'; style-src 'self'` passes cleanly.
export default defineConfig({
  base: '/console/',
  plugins: [vue()],
  server: {
    host: '127.0.0.1',
    port: 5173,
    proxy: {
      '/api': {
        target: 'http://127.0.0.1:8090',
        changeOrigin: false,
      },
    },
  },
  build: {
    outDir: 'dist',
    emptyOutDir: true,
    cssCodeSplit: false,
    assetsInlineLimit: 0,
    sourcemap: false,
    rollupOptions: {
      output: {
        inlineDynamicImports: true,
        entryFileNames: 'app.js',
        chunkFileNames: 'app.js',
        assetFileNames: (assetInfo) => {
          if (assetInfo.names?.some((n) => n.endsWith('.css')) || assetInfo.name?.endsWith('.css')) {
            return 'app.css';
          }
          return '[name][extname]';
        },
      },
    },
  },
});
