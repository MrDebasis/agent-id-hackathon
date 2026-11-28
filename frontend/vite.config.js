import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// The page runs on 5181 and reaches the backend (8091) through this proxy, so the browser sees one address.
// /agent is proxied too: it is where Agora will reach the model relay (and later the tools) through a tunnel.
export default defineConfig({
  plugins: [react()],
  server: {
    port: 5181,
    strictPort: true,
    allowedHosts: ['.ngrok-free.dev', '.ngrok-free.app'],
    proxy: {
      '/api': 'http://localhost:8091',
      '/agent': 'http://localhost:8091',
    },
  },
});
