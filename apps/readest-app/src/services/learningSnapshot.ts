import { BaseDirectory, writeTextFile } from '@tauri-apps/plugin-fs';
import { Book } from '@/types/book';
import { getOSPlatform } from '@/utils/misc';

// The reader's own library remains the sole source of truth. This is a bounded,
// private Android cache consumed by the native opt-in SAF writer.
let pending: Promise<void> = Promise.resolve();
export function checkpointLearningLibrary(books: Book[]): void {
  if (typeof window === 'undefined' || getOSPlatform() !== 'android') return;
  const live = books.filter((b) => !b.deletedAt);
  const recent = [...live].sort((a, b) => b.updatedAt - a.updatedAt).slice(0, 250);
  const records = recent.filter((b) => /^[a-zA-Z0-9_-]{1,80}$/.test(b.hash)).map((b) => {
    const progress = b.readingStatus === 'finished' ? 100 :
      b.progress && b.progress[1] > 0
        ? Math.max(0, Math.min(100, Math.round(100 * b.progress[0] / b.progress[1]))) : null;
    return {
      id: b.hash, kind: 'book', title: (b.title || 'Untitled').slice(0, 200),
      author: (b.author || '').slice(0, 200), status: b.readingStatus || (progress ? 'reading' : 'unread'),
      progress, updatedAt: new Date(Number.isFinite(b.updatedAt) ? b.updatedAt : 0).toISOString(),
      notes: b.format,
    };
  });
  const snapshot = JSON.stringify({ version: 1, total: live.length, records });
  // Serialize writes so a slow checkpoint cannot overwrite a newer one. Errors
  // are isolated from the real library save path.
  pending = pending.then(() => writeTextFile('readerhub-learning.json', snapshot,
    { baseDir: BaseDirectory.AppData })).catch((e) => { console.warn('ReaderHub snapshot unavailable', e); });
}
