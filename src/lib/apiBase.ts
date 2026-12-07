import { Capacitor } from '@capacitor/core';

const DEFAULT_ANDROID_API_BASE = 'https://moodsonix-web2-0.vercel.app';
const envApiBase = (import.meta.env.VITE_API_BASE || '').trim().replace(/\/+$/, '');

export const API_BASE = Capacitor.isNativePlatform()
  ? (envApiBase || DEFAULT_ANDROID_API_BASE)
  : '';

export function apiUrl(path: string): string {
  const normalizedPath = path.startsWith('/') ? path : `/${path}`;
  return `${API_BASE}${normalizedPath}`;
}
