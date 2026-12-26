# ReaderHub • Stage 1
Based on Readest, with its original AGPL license and source preserved. The reader and media engine are unchanged. Local EPUB and PDF files can be imported from Android storage. DRM-protected Google Play Books and private Play Books reading positions are not accessible; download DRM-free personal files you are authorized to export and re-import them here.

## Connect
Open ReaderHub and visit its library. Open the separate ReaderHub Sync launcher entry, select your Obsidian vault root and press Sync. LifeHub can also open this settings screen. When the main reader is active, its library checkpoints are exported automatically about every 30 seconds, and on pause. The snapshot contains titles, authors, formats and progress for the latest 250 non-deleted books, not book contents, private file paths or account data. Directly choose the same vault in IntellectualHub and LifeHub. ReaderHub uses the same managed index/record note and JSON format as IntellectualHub.

No book import/export features are removed from Readest. Generated notes should not be edited in place; move any conflicting note outside the managed folder before syncing. Removed records disappear from the index and summary, while prior notes remain to prevent data loss. Disconnect stops writes but leaves already exported files.

## Build
GitHub Actions → ReaderHub Android. ARM64-only debug preview, no desktop/iOS/emulator tests. The build still requires upstream Next.js, Rust, Android NDK and Gradle. It will be slower than a Flutter-only application. Keep backups before changing preview builds because CI debug signing can change.
