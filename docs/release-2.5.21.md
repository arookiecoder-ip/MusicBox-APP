## Playback fixes

- Music Box resumes phone playback after a call if music was playing beforehand. It retries temporary server failures during playback recovery and honors a manual pause.
- If a queued song still returns HTTP 404 after a retry, Music Box advances to the next song. It pauses at the end of the queue.
