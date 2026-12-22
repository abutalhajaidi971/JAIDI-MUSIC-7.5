package com.jaidimusic.app;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Outline;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.interpolator.view.animation.FastOutSlowInInterpolator;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lightweight translucent floating mini audio player launched ONLY when an external
 * app (e.g. File Manager) opens an audio file via Intent.ACTION_VIEW.
 * Leaves MainActivity and the full app 100% untouched.
 */
public class PopupAudioPlayerActivity extends AppCompatActivity {

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService metaExecutor = Executors.newSingleThreadExecutor();

    private View backdropView;
    private View cardView;
    private ImageView artworkView;
    private TextView titleView;
    private TextView artistView;
    private ImageButton playPauseBtn;
    private SeekBar seekBar;
    private TextView currentTimeView;
    private TextView durationView;

    private MediaPlayer mediaPlayer;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private Uri currentUri;
    private boolean isPrepared = false;
    private boolean isScrubbing = false;
    private boolean isClosing = false;
    private int durationMs = 0;

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        if (change == AudioManager.AUDIOFOCUS_LOSS
                || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            if (isPlaying()) {
                pausePlayback();
            }
        }
    };

    private final Runnable progressTicker = new Runnable() {
        @Override
        public void run() {
            if (isClosing || mediaPlayer == null || !isPrepared) return;
            if (!isScrubbing) {
                try {
                    int pos = Math.max(0, mediaPlayer.getCurrentPosition());
                    int dur = Math.max(durationMs, 1);
                    seekBar.setProgress(Math.min(1000, (int) ((pos * 1000L) / dur)));
                    currentTimeView.setText(formatTime(pos));
                } catch (Exception ignored) {}
            }
            if (isPlaying()) {
                mainHandler.postDelayed(this, 250L);
            }
        }
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_popup_audio_player);

        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);

        backdropView = findViewById(R.id.popupBackdrop);
        cardView = findViewById(R.id.popupCard);
        artworkView = findViewById(R.id.popupArtwork);
        titleView = findViewById(R.id.popupTitle);
        artistView = findViewById(R.id.popupArtist);
        playPauseBtn = findViewById(R.id.popupPlayPause);
        seekBar = findViewById(R.id.popupSeekbar);
        currentTimeView = findViewById(R.id.popupCurrentTime);
        durationView = findViewById(R.id.popupDuration);

        // Clip rounded square album artwork cleanly to 14dp radius
        final float radiusPx = 14f * getResources().getDisplayMetrics().density;
        artworkView.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radiusPx);
            }
        });
        artworkView.setClipToOutline(true);

        // Tapping outside the popup card immediately stops audio and closes cleanly
        backdropView.setOnClickListener(v -> stopAndClose());
        cardView.setOnClickListener(v -> {
            // Consume clicks inside the card so it does not dismiss
        });

        playPauseBtn.setOnClickListener(v -> togglePlayPause());

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser && durationMs > 0) {
                    int previewMs = (int) ((progress * (long) durationMs) / 1000L);
                    currentTimeView.setText(formatTime(previewMs));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
                isScrubbing = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                isScrubbing = false;
                if (mediaPlayer != null && isPrepared && durationMs > 0) {
                    int targetMs = (int) ((sb.getProgress() * (long) durationMs) / 1000L);
                    try {
                        mediaPlayer.seekTo(targetMs);
                        currentTimeView.setText(formatTime(targetMs));
                    } catch (Exception ignored) {}
                    if (isPlaying()) {
                        mainHandler.removeCallbacks(progressTicker);
                        mainHandler.post(progressTicker);
                    }
                }
            }
        });

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                stopAndClose();
            }
        });

        // Subtle crisp entrance animation
        backdropView.setAlpha(0f);
        cardView.setAlpha(0f);
        cardView.setScaleX(0.94f);
        cardView.setScaleY(0.94f);
        backdropView.animate().alpha(1f).setDuration(150L).start();
        cardView.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(180L)
                .setInterpolator(new FastOutSlowInInterpolator())
                .start();

        handleIncomingIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    private void handleIncomingIntent(@Nullable Intent intent) {
        if (intent == null || intent.getData() == null) {
            Toast.makeText(this, "Could not open audio file.", Toast.LENGTH_SHORT).show();
            stopAndClose();
            return;
        }
        Uri uri = intent.getData();
        currentUri = uri;

        // Show immediate fallback filename while metadata loads
        String fallbackTitle = cleanFilename(queryDisplayName(uri));
        titleView.setText(fallbackTitle);
        artistView.setText("Unknown Artist");
        artworkView.setImageResource(R.drawable.ic_headphones_logo);
        currentTimeView.setText("00:00");
        durationView.setText("00:00");
        seekBar.setProgress(0);
        playPauseBtn.setImageResource(R.drawable.ic_pause);

        loadMetadataAsync(uri, fallbackTitle);
        startPlayback(uri);
    }

    private void loadMetadataAsync(final Uri uri, final String fallbackTitle) {
        metaExecutor.execute(() -> {
            String title = fallbackTitle;
            String artist = "Unknown Artist";
            Bitmap artBmp = null;
            int metaDur = 0;

            MediaMetadataRetriever mmr = null;
            try {
                mmr = new MediaMetadataRetriever();
                mmr.setDataSource(getApplicationContext(), uri);

                String mTitle = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
                if (mTitle != null && !mTitle.trim().isEmpty()) {
                    title = mTitle.trim();
                }

                String mArtist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
                if (mArtist != null && !mArtist.trim().isEmpty()) {
                    artist = mArtist.trim();
                }

                String mDur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (mDur != null) {
                    try {
                        metaDur = Math.max(0, Integer.parseInt(mDur));
                    } catch (NumberFormatException ignored) {}
                }

                byte[] pic = mmr.getEmbeddedPicture();
                if (pic != null && pic.length > 0) {
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(pic, 0, pic.length, bounds);
                    int sample = 1;
                    while (bounds.outWidth / sample > 256 || bounds.outHeight / sample > 256) {
                        sample *= 2;
                    }
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inSampleSize = sample;
                    artBmp = BitmapFactory.decodeByteArray(pic, 0, pic.length, opts);
                }
            } catch (Throwable ignored) {
            } finally {
                if (mmr != null) {
                    try {
                        mmr.release();
                    } catch (Throwable ignored) {}
                }
            }

            final String fTitle = title;
            final String fArtist = artist;
            final Bitmap fArt = artBmp;
            final int fDur = metaDur;

            mainHandler.post(() -> {
                if (isClosing || !uri.equals(currentUri)) {
                    if (fArt != null && !fArt.isRecycled()) fArt.recycle();
                    return;
                }
                titleView.setText(fTitle);
                artistView.setText(fArtist);
                if (fArt != null) {
                    artworkView.setImageBitmap(fArt);
                }
                if (fDur > 0 && durationMs <= 0) {
                    durationMs = fDur;
                    durationView.setText(formatTime(fDur));
                }
            });
        });
    }

    private void startPlayback(Uri uri) {
        releasePlayerOnly();
        isPrepared = false;
        requestAudioFocus();

        try {
            mediaPlayer = new MediaPlayer();
            mediaPlayer.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
            mediaPlayer.setDataSource(getApplicationContext(), uri);

            mediaPlayer.setOnPreparedListener(mp -> {
                if (isClosing || mp != mediaPlayer) {
                    try { mp.release(); } catch (Exception ignored) {}
                    return;
                }
                isPrepared = true;
                try {
                    int dur = mp.getDuration();
                    if (dur > 0) {
                        durationMs = dur;
                        durationView.setText(formatTime(dur));
                    }
                    mp.start();
                    playPauseBtn.setImageResource(R.drawable.ic_pause);
                    mainHandler.removeCallbacks(progressTicker);
                    mainHandler.post(progressTicker);
                } catch (Exception ignored) {
                    Toast.makeText(this, "Unable to play this audio file.", Toast.LENGTH_SHORT).show();
                    stopAndClose();
                }
            });

            mediaPlayer.setOnCompletionListener(mp -> {
                if (isClosing) return;
                mainHandler.removeCallbacks(progressTicker);
                try {
                    mp.seekTo(0);
                } catch (Exception ignored) {}
                seekBar.setProgress(0);
                currentTimeView.setText("00:00");
                playPauseBtn.setImageResource(R.drawable.ic_play);
            });

            mediaPlayer.setOnErrorListener((mp, what, extra) -> {
                Toast.makeText(this, "Unsupported or unreadable audio file.", Toast.LENGTH_SHORT).show();
                stopAndClose();
                return true;
            });

            mediaPlayer.prepareAsync();
        } catch (Exception e) {
            Toast.makeText(this, "Cannot play this audio file.", Toast.LENGTH_SHORT).show();
            stopAndClose();
        }
    }

    private void togglePlayPause() {
        if (mediaPlayer == null || !isPrepared) return;
        if (isPlaying()) {
            pausePlayback();
        } else {
            resumePlayback();
        }
    }

    private void pausePlayback() {
        mainHandler.removeCallbacks(progressTicker);
        try {
            if (mediaPlayer != null && isPrepared && mediaPlayer.isPlaying()) {
                mediaPlayer.pause();
            }
        } catch (Exception ignored) {}
        playPauseBtn.setImageResource(R.drawable.ic_play);
    }

    private void resumePlayback() {
        requestAudioFocus();
        try {
            if (mediaPlayer != null && isPrepared) {
                mediaPlayer.start();
                playPauseBtn.setImageResource(R.drawable.ic_pause);
                mainHandler.removeCallbacks(progressTicker);
                mainHandler.post(progressTicker);
            }
        } catch (Exception ignored) {}
    }

    private boolean isPlaying() {
        try {
            return mediaPlayer != null && isPrepared && mediaPlayer.isPlaying();
        } catch (Exception ignored) {
            return false;
        }
    }

    private void requestAudioFocus() {
        if (audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setOnAudioFocusChangeListener(focusListener)
                        .build();
                audioManager.requestAudioFocus(focusRequest);
            } else {
                audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Exception ignored) {}
    }

    private void abandonAudioFocus() {
        if (audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focusRequest != null) {
                audioManager.abandonAudioFocusRequest(focusRequest);
                focusRequest = null;
            } else {
                audioManager.abandonAudioFocus(focusListener);
            }
        } catch (Exception ignored) {}
    }

    private void releasePlayerOnly() {
        mainHandler.removeCallbacks(progressTicker);
        isPrepared = false;
        if (mediaPlayer != null) {
            try {
                if (mediaPlayer.isPlaying()) mediaPlayer.stop();
            } catch (Exception ignored) {}
            try {
                mediaPlayer.release();
            } catch (Exception ignored) {}
            mediaPlayer = null;
        }
        abandonAudioFocus();
    }

    private void stopAndClose() {
        if (isClosing) return;
        isClosing = true;
        releasePlayerOnly();
        finish();
        overridePendingTransition(0, 0);
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Guarantee no audio keeps running in the background if user leaves the popup
        if (!isClosing) {
            stopAndClose();
        }
    }

    @Override
    protected void onDestroy() {
        isClosing = true;
        releasePlayerOnly();
        mainHandler.removeCallbacksAndMessages(null);
        metaExecutor.shutdownNow();
        super.onDestroy();
    }

    private String queryDisplayName(Uri uri) {
        if ("content".equalsIgnoreCase(uri.getScheme())) {
            Cursor c = null;
            try {
                c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
                if (c != null && c.moveToFirst()) {
                    int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (idx >= 0) {
                        String name = c.getString(idx);
                        if (name != null && !name.trim().isEmpty()) return name.trim();
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) {
                    try { c.close(); } catch (Throwable ignored) {}
                }
            }
        }
        String last = uri.getLastPathSegment();
        return (last != null && !last.trim().isEmpty()) ? last.trim() : "Audio Track";
    }

    private String cleanFilename(String name) {
        if (name == null || name.trim().isEmpty()) return "Audio Track";
        String base = name.trim();
        int slash = base.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < base.length()) base = base.substring(slash + 1);
        int dot = base.lastIndexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        base = base.replace('_', ' ').replaceAll("\\s+", " ").trim();
        return base.isEmpty() ? "Audio Track" : base;
    }

    private String formatTime(int ms) {
        int totalSec = Math.max(0, ms / 1000);
        int mins = totalSec / 60;
        int secs = totalSec % 60;
        return String.format(Locale.US, "%02d:%02d", mins, secs);
    }
}
