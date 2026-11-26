/// <reference types="vitest/config" />
import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import path from 'node:path';

export default defineConfig({
  plugins: [react()],
  resolve: { alias: { '@': path.resolve(__dirname, 'src') } },
  server: { port: 5173, proxy: { '/api': { target: 'http://localhost:8080', changeOrigin: false } } },
  build: {
    outDir: 'dist',
    sourcemap: false,
    rollupOptions: {
      output: {
        manualChunks: { mui: ['@mui/material', '@mui/icons-material'], vendor: ['react', 'react-dom', 'react-router-dom', '@reduxjs/toolkit', 'react-redux'] },
      },
    },
  },
  test: {
    environment: './src/test/jsdom-env.ts',
    globals: true,
    setupFiles: ['src/test/setup.ts'],
    css: false,
    testTimeout: 20000,
    pool: 'forks',
  },
});
