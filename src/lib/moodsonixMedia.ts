import { Capacitor, registerPlugin, type PluginListenerHandle } from '@capacitor/core';

export type NativePlaybackState = 'playing' | 'paused' | 'buffering' | 'none';
export type MediaActionType = 'play' | 'pause' | 'next' | 'previous' | 'seekTo';

export interface MediaActionEvent {
  action: MediaActionType;
  seekTime?: number;
}

export interface SetMetadataOptions {
  title: string;
  artist: string;
  artworkUrl: string;
  durationMs: number;
  songId?: string;
  audioUrl?: string;
}

export interface SetPlaybackStateOptions {
  state: NativePlaybackState;
  positionMs: number;
}

export interface QueueTrackSnapshot {
  id: string;
  title: string;
  artist: string;
  thumbnail: string;
  duration: number;
  audioUrl?: string;
}

export interface SyncQueueOptions {
  tracks: QueueTrackSnapshot[];
  repeatMode: 'off' | 'one' | 'all';
  isShuffled: boolean;
}

export interface BackgroundHandoffState {
  active: boolean;
  songId?: string;
  positionMs?: number;
  isPlaying?: boolean;
}

export interface MoodsonixMediaPlugin {
  setMetadata(options: SetMetadataOptions): Promise<void>;
  setPlaybackState(options: SetPlaybackStateOptions): Promise<void>;
  syncQueue(options: SyncQueueOptions): Promise<void>;
  openExternalAuth(options: { url: string }): Promise<void>;
  takeBackgroundHandoff(): Promise<BackgroundHandoffState>;
  addListener(
    eventName: 'mediaAction',
    listenerFunc: (event: MediaActionEvent) => void
  ): Promise<PluginListenerHandle>;
}

const MoodsonixMediaNative = registerPlugin<MoodsonixMediaPlugin>('MoodsonixMedia');

export const MoodsonixMedia = {
  isAvailable(): boolean {
    return Capacitor.isNativePlatform();
  },

  async setMetadata(options: SetMetadataOptions): Promise<void> {
    if (!Capacitor.isNativePlatform()) return;
    try {
      await MoodsonixMediaNative.setMetadata(options);
    } catch (err) {
      console.warn('[Moodsonix] MoodsonixMedia.setMetadata failed:', err);
    }
  },

  async setPlaybackState(options: SetPlaybackStateOptions): Promise<void> {
    if (!Capacitor.isNativePlatform()) return;
    try {
      await MoodsonixMediaNative.setPlaybackState(options);
    } catch (err) {
      console.warn('[Moodsonix] MoodsonixMedia.setPlaybackState failed:', err);
    }
  },

  async syncQueue(options: SyncQueueOptions): Promise<void> {
    if (!Capacitor.isNativePlatform()) return;
    try {
      await MoodsonixMediaNative.syncQueue(options);
    } catch (err) {
      console.warn('[Moodsonix] MoodsonixMedia.syncQueue failed:', err);
    }
  },

  async openExternalAuth(url: string): Promise<void> {
    if (!Capacitor.isNativePlatform()) return;
    await MoodsonixMediaNative.openExternalAuth({ url });
  },

  async takeBackgroundHandoff(): Promise<BackgroundHandoffState> {
    if (!Capacitor.isNativePlatform()) return { active: false };
    try {
      return await MoodsonixMediaNative.takeBackgroundHandoff();
    } catch {
      return { active: false };
    }
  },

  async addMediaActionListener(
    listener: (event: MediaActionEvent) => void
  ): Promise<PluginListenerHandle | null> {
    if (!Capacitor.isNativePlatform()) return null;
    try {
      return await MoodsonixMediaNative.addListener('mediaAction', listener);
    } catch (err) {
      console.warn('[Moodsonix] MoodsonixMedia.addListener failed:', err);
      return null;
    }
  }
};
