import type { CapacitorConfig } from '@capacitor/cli';

const config: CapacitorConfig = {
  appId: 'com.moodsonix.app',
  appName: 'Moodsonix',
  webDir: 'dist',
  server: {
    androidScheme: 'https',
    hostname: 'localhost',
    allowNavigation: [
      'https://moodsonix-web2-0.vercel.app',
      'https://*.youtube.com',
      'https://*.youtube-nocookie.com',
      'https://*.ytimg.com',
      'https://*.googlevideo.com',
      'https://*.supabase.co',
      'https://accounts.google.com'
    ]
  },
  android: {
    allowMixedContent: true,
    backgroundColor: '#0A0A0F'
  }
};

export default config;
