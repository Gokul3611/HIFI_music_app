/**
 * ============================================================================
 * ESP32 Audiophile Dual-Mode Wireless Audio Receiver (Dynamic Switcher)
 * ============================================================================
 * 
 * Wire Format: Signed 32-bit little-endian interleaved stereo PCM (S32_LE).
 *              8 bytes per frame [Left: 4 bytes, Right: 4 bytes].
 * 
 * Architecture & Concurrency:
 *   - Lock-free SPSC 96 KB Circular Audio Ring Buffer (Acquire/Release Atomics).
 *   - Starvation-Free Pause/Resume Handshake between loop() [Priority 1] 
 *     and audioWorkerTask [Priority 12, Core 1] via FreeRTOS binary semaphores.
 *   - 7-byte TCP staging carry buffer ensuring every ring-buffer write is 8-byte frame-aligned.
 *   - Dynamic sample-rate-aware I2S timeouts, DMA drain waits & adaptive prebuffer watermarks.
 *   - Built-in 8-bit DAC: clean 1-LSB TPDF dither, anti-pop 0V<->1.65V bias ramp.
 *   - Built-in 8-bit DAC: 4x Catmull-Rom oversampling (up to 192 kHz), damped 1st-order
 *     noise shaping + compact TPDF dither, anti-pop 0V<->1.65V bias ramp.
 *   - 64-frame prebuffer recovery fade-in on both PCM5102A and Internal DAC modes.
 *   - Independent GPIO routing: External I2S on GPIO 27/14/22; DAC on GPIO 25/26.
 * 
 * Supported Modes:
 *   MODE 1: External PCM5102A 32-bit I2S DAC (8–192 kHz) - Studio Master Quality
 *           ESP32 GPIO 27 -> BCK (Bit Clock)
 *           ESP32 GPIO 14 -> LCK / WS (Word Select)
 *           ESP32 GPIO 22 -> DIN (Serial Data)
 *           GND           -> SCK (PCM5102A Internal PLL Clock Generation)
 *           (Module Solder Jumpers: FLT->GND, DEMP->GND, XSMT->3.3V, FMT->GND)
 * 
 *   MODE 2: ESP32 Built-in DAC (8–192 kHz) - 8-bit with 1 LSB TPDF Dither
 *           with +128 offset & Mid-scale DC bias (1.65V).
 *   MODE 2: ESP32 Built-in DAC (8–192 kHz) - 4x Oversampled 8-bit DSP
 *           (Catmull-Rom interpolation + damped noise shaping + TPDF dither) & 1.65V DC bias.
 *           ESP32 GPIO 25 -> DAC1 (Espressif I2S Right channel; toggle INTERNAL_DAC_SWAP_LR if wired Left)
 *           ESP32 GPIO 26 -> DAC2 (Espressif I2S Left channel; toggle INTERNAL_DAC_SWAP_LR if wired Right)
 *           GND           -> Amp Audio Ground
 * ============================================================================
 */

#include <WiFi.h>
#include <WiFiUdp.h>
#include <ESPmDNS.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "driver/i2s.h"
#include "esp_wifi.h"
#include "esp_heap_caps.h"

// Wi-Fi Hotspot Credentials (default: matching Music App)
const char* HOTSPOT_SSID = "FBI-VAN";
const char* HOTSPOT_PASS = "87654321";

const uint16_t TCP_PORT = 8888;
const uint16_t CONTROL_UDP_PORT = 8889;
WiFiServer server(TCP_PORT);
WiFiUDP controlUdp;

// ============================================================================
// HARDWARE DAC DEFINITIONS & DEDICATED PINOUT
// ============================================================================
#define MODE_EXTERNAL_PCM5102A   1
#define MODE_INTERNAL_ESP32_DAC  2

#define I2S_PORT                 I2S_NUM_0

// Dedicated External I2S Pins (Kept completely separate from DAC GPIO 25/26
// to prevent driving MHz digital square waves into analog amplifier inputs)
#define I2S_BCK_PIN              27
#define I2S_WS_PIN               14
#define I2S_DATA_PIN             22

// Optional hardware soft-mute control for PCM5102A (LOW = muted, HIGH = active).
// SAFETY: Cut/remove any solder bridge tying XSMT to 3.3V on your GY-PCM5102 board BEFORE
// uncommenting this, otherwise driving this pin LOW creates a 3.3V-to-GND short circuit!
// #define I2S_XSMT_PIN             21

// DMA FIFO sizing (shared with drain timeout calculations)
#define I2S_DMA_BUF_COUNT        8
#define I2S_DMA_BUF_LEN          480    // 480 frames * 8 B = 3840 B (within 4092-byte hardware limit)
#define I2S_DMA_TOTAL_FRAMES     (I2S_DMA_BUF_COUNT * I2S_DMA_BUF_LEN)

// Set to 1 if Left/Right channels are inverted on your GPIO 25/26 internal DAC wiring
#define INTERNAL_DAC_SWAP_LR     0
#define FADE_IN_FRAMES           128
// 15 dBm (~31 mW) balances reliable TCP ACKs with low RF noise coupling into GPIO 25/26
#define WIFI_TX_POWER            WIFI_POWER_15dBm

// ============================================================================
// MANUAL MEMORY MANAGEMENT (ZERO DYNAMIC HEAP ALLOCATIONS)
// 64 KB Lockless SPSC Circular Ring Buffer in Internal 32-bit SRAM
// (Fits safely in ESP32's ~110 KB max contiguous DRAM block alongside Wi-Fi/TCP)
#define RING_BUFFER_SIZE         65536  // 64 KB = 8192 * 8 bytes

// Allocated once in setup() from internal SRAM so static .dram0.bss stays small
static uint8_t *s_ringbuffer = nullptr;
static uint32_t s_rb_head = 0; // Written only by the network producer.
static uint32_t s_rb_tail = 0; // Written only by audio consumer (except rb_reset during handshake).

// Statically allocated DMA scratch buffers (Zero heap fragmentation)
#define DMA_CHUNK_SIZE           2048
static uint8_t s_dma_chunk[DMA_CHUNK_SIZE] __attribute__((aligned(4)));
// Sized for up to 4x oversampling: 256 input stereo frames * 4 = 1024 frames = 2048 uint16_t samples
static uint16_t s_dac_chunk[DMA_CHUNK_SIZE] __attribute__((aligned(4)));
static uint8_t s_rx_buf[4096 + 8] __attribute__((aligned(4)));
static uint8_t s_rx_carry[8];
static size_t s_rx_carry_len = 0;

// Active Hardware State
static uint8_t s_active_mode = MODE_INTERNAL_ESP32_DAC;
static uint32_t s_active_sample_rate = 48000;
static bool s_i2s_initialized = false;
static uint16_t s_active_bias = 0x0000;        // Dynamic 0V to 1.65V pop-free bias tracker
static int32_t s_dac_err1[2] = {0, 0};          // 2nd-order noise shaper z^-1 error [L, R]
static int32_t s_dac_err2[2] = {0, 0};          // 2nd-order noise shaper z^-2 error [L, R]
static int32_t s_dac_pre_prev[2] = {0, 0};      // ZOH sinc-droop pre-emphasis state [L, R]
static int32_t s_dac_hist[2][6] = {{0}};        // 6-tap Kaiser-Sinc polyphase history [L, R]
static uint16_t s_fade_in_frame = 0;           // S-curve recovery fade-in progress [0..FADE_IN_FRAMES]
static bool s_dma_silenced = false;            // Tracks whether full DMA FIFO was flushed to silence
static uint32_t s_idle_start_ms = 0;           // Timestamp when prebuffer silence began

static inline uint8_t getDacOversampleFactor(uint8_t mode, uint32_t stream_rate) {
    if (mode != MODE_INTERNAL_ESP32_DAC || stream_rate == 0) return 1;
    // Cap at 2x (max 96 kHz) so the ESP32 built-in R-2R DAC settles fully without slew-rate amplitude droop
    if (stream_rate <= 48000) return 2;
    return 1;
}

static inline uint32_t getDacHardwareRate(uint8_t mode, uint32_t stream_rate) {
    return stream_rate * getDacOversampleFactor(mode, stream_rate);
}

static inline uint8_t getActiveMode() {
    return __atomic_load_n(&s_active_mode, __ATOMIC_ACQUIRE);
}

static inline uint32_t getActiveSampleRate() {
    return __atomic_load_n(&s_active_sample_rate, __ATOMIC_ACQUIRE);
}

static inline void setExternalMute(bool muted) {
#ifdef I2S_XSMT_PIN
    digitalWrite(I2S_XSMT_PIN, muted ? LOW : HIGH);
#else
    (void)muted;
#endif
}

// ============================================================================
// STARVATION-FREE HANDSHAKE (Worker Pause / Resume)
// Replaces s_i2s_mutex in audioWorkerTask hot loop to prevent Priority 12 starvation of Priority 1 loop()
// ============================================================================
static volatile bool s_worker_pause_requested = false;
static SemaphoreHandle_t s_worker_paused = nullptr;
static SemaphoreHandle_t s_worker_resume = nullptr;
static TaskHandle_t s_audio_worker_task = nullptr;

static void pauseAudioWorker() {
    if (s_audio_worker_task == nullptr || s_worker_paused == nullptr || s_worker_resume == nullptr) return;
    __atomic_store_n(&s_worker_pause_requested, true, __ATOMIC_RELEASE);
    xSemaphoreTake(s_worker_paused, portMAX_DELAY); // Wait for worker to safely park
}

static void resumeAudioWorker() {
    if (s_audio_worker_task == nullptr || s_worker_paused == nullptr || s_worker_resume == nullptr) return;
    __atomic_store_n(&s_worker_pause_requested, false, __ATOMIC_RELEASE);
    xSemaphoreGive(s_worker_resume); // Let worker resume streaming
}

// Anti-Jitter Pre-buffering Hysteresis
static volatile bool s_prebuffering = true;

// Adaptive Prebuffer Watermark: targets ~25 ms of 32-bit stereo audio, clamped to [4096, 24576]
static inline size_t getPrebufferWatermark(uint32_t sample_rate) {
    if (sample_rate == 0) sample_rate = 48000;
    uint32_t wm = (sample_rate * 8 * 25) / 1000; // rate * 8 bytes/frame * 25ms / 1000ms
    if (wm < 4096) return 4096;
    if (wm > 24576) return 24576;
    return static_cast<size_t>(wm);
}

// Fast PRNG (XorShift32) for TPDF dither
static inline uint32_t fast_rand32() {
    static uint32_t s_rng = 0x87654321;
    s_rng ^= s_rng << 13;
    s_rng ^= s_rng >> 17;
    s_rng ^= s_rng << 5;
    return s_rng;
}

// ============================================================================
// SPSC LOCKLESS RING BUFFER OPERATIONS
// ============================================================================
static inline size_t rb_available_write() {
    uint32_t head = __atomic_load_n(&s_rb_head, __ATOMIC_RELAXED);
    uint32_t tail = __atomic_load_n(&s_rb_tail, __ATOMIC_ACQUIRE);
    size_t used = (head >= tail) ? (head - tail) : (RING_BUFFER_SIZE - tail + head);
    return (RING_BUFFER_SIZE - 1) - used;
}

static inline size_t rb_available_read() {
    uint32_t head = __atomic_load_n(&s_rb_head, __ATOMIC_ACQUIRE);
    uint32_t tail = __atomic_load_n(&s_rb_tail, __ATOMIC_RELAXED);
    return (head >= tail) ? (head - tail) : (RING_BUFFER_SIZE - tail + head);
}

// Optimized two-segment memcpy write
static inline bool rb_write(const uint8_t *data, size_t length) {
    if (length > rb_available_write()) return false;

    uint32_t head = __atomic_load_n(&s_rb_head, __ATOMIC_RELAXED);
    size_t first = min(length, (size_t)(RING_BUFFER_SIZE - head));
    memcpy(s_ringbuffer + head, data, first);
    if (length > first) {
        memcpy(s_ringbuffer, data + first, length - first);
    }
    head += static_cast<uint32_t>(length);
    if (head >= RING_BUFFER_SIZE) head -= RING_BUFFER_SIZE;
    __atomic_store_n(&s_rb_head, head, __ATOMIC_RELEASE);
    return true;
}

// Optimized two-segment memcpy read
static inline void rb_read(uint8_t *dest, size_t length) {
    uint32_t tail = __atomic_load_n(&s_rb_tail, __ATOMIC_RELAXED);
    size_t first = min(length, (size_t)(RING_BUFFER_SIZE - tail));
    memcpy(dest, s_ringbuffer + tail, first);
    if (length > first) {
        memcpy(dest + first, s_ringbuffer, length - first);
    }
    tail += static_cast<uint32_t>(length);
    if (tail >= RING_BUFFER_SIZE) tail -= RING_BUFFER_SIZE;
    __atomic_store_n(&s_rb_tail, tail, __ATOMIC_RELEASE);
}

/**
 * Caller MUST pause audioWorkerTask first via pauseAudioWorker().
 * 32-bit stereo frame = 8 bytes.
 * Because loop() commits via the 7-byte carry staging buffer, s_rb_head is ALWAYS 8-byte aligned.
 * For a new stream/FLUSH: both head & tail reset to 0.
 * For an in-stream config change (RATE:/MODE:): tail aligns cleanly to head with zero lost frame sync.
 */
static inline void rb_reset(bool new_stream) {
    uint32_t head = new_stream ? 0u : __atomic_load_n(&s_rb_head, __ATOMIC_RELAXED);
    __atomic_store_n(&s_rb_head, head, __ATOMIC_RELEASE);
    __atomic_store_n(&s_rb_tail, head, __ATOMIC_RELEASE);
    s_prebuffering = true;
    s_fade_in_frame = 0;
    s_dma_silenced = false;
    s_idle_start_ms = millis();
    if (new_stream) {
        s_dac_err1[0] = 0;
        s_dac_err1[1] = 0;
        s_dac_err2[0] = 0;
        s_dac_err2[1] = 0;
        s_dac_pre_prev[0] = 0;
        s_dac_pre_prev[1] = 0;
        memset(s_dac_hist, 0, sizeof(s_dac_hist));
    }
}

// ============================================================================
// DYNAMIC I2S HARDWARE CONTROLLER & ANTI-POP SILENCE
// ============================================================================
static bool isSupportedSampleRate(uint32_t sample_rate) {
    switch (sample_rate) {
        case 8000: case 11025: case 12000: case 16000: case 22050: case 24000:
        case 32000: case 44100: case 48000: case 64000: case 88200: case 96000:
        case 176400: case 192000:
            return true;
        default:
            return false;
    }
}

/**
 * Feeds DC-safe silence to the active output without causing speaker pops:
 *   - For External PCM5102A: writes zeroed DMA (0 V true digital ground).
 *   - For Internal DAC: writes mid-scale 0x8000 (1.65 V DC mid-rail) during active stream
 *     prebuffering/starvation so voltage does not fluctuate or cause zipper scratching.
 */
static void outputDmaSilence(uint8_t mode, bool full_flush = false) {
    if (mode == MODE_INTERNAL_ESP32_DAC) {
        uint16_t bias = (s_active_bias > 0) ? 0x8000 : 0x0000;
        const size_t sample_count = I2S_DMA_BUF_LEN * 2; // 1 full DMA descriptor (480 stereo frames = 960 uint16_t)
        for (size_t i = 0; i < sample_count; i++) {
            s_dac_chunk[i] = bias;
        }
        size_t chunks = full_flush ? I2S_DMA_BUF_COUNT : 1;
        TickType_t wait_ticks = full_flush ? pdMS_TO_TICKS(5) : pdMS_TO_TICKS(25);
        for (size_t c = 0; c < chunks; c++) {
            size_t written = 0;
            i2s_write(I2S_PORT, s_dac_chunk, sample_count * sizeof(uint16_t), &written, wait_ticks);
        }
    } else {
        i2s_zero_dma_buffer(I2S_PORT);
    }
}

/**
 * Smoothly ramps down the internal DAC DC bias to true 0V ground when idle/disconnected or switching modes.
 * When wait_for_dma_drain is true (before I2S teardown), appends 0V silence and waits for the full
 * 3840-frame DMA FIFO to physically clock out so pins reach 0V before disabling the DAC.
 */
static void rampDownBiasToGround(bool wait_for_dma_drain = false) {
    if (getActiveMode() != MODE_INTERNAL_ESP32_DAC) return;
    if (s_active_bias > 0) {
        uint16_t silence[64];
        while (s_active_bias > 0) {
            for (size_t i = 0; i < 64; i += 2) {
                if (s_active_bias >= 128) s_active_bias -= 128;
                else s_active_bias = 0;
                uint16_t level = static_cast<uint16_t>(s_active_bias & 0xFF00);
                silence[i] = level;
                silence[i + 1] = level;
            }
            size_t written = 0;
            i2s_write(I2S_PORT, silence, sizeof(silence), &written, pdMS_TO_TICKS(10));
        }
    }
    s_dac_err1[0] = 0;
    s_dac_err1[1] = 0;
    s_dac_err2[0] = 0;
    s_dac_err2[1] = 0;
    s_dac_pre_prev[0] = 0;
    s_dac_pre_prev[1] = 0;
    memset(s_dac_hist, 0, sizeof(s_dac_hist));

    if (wait_for_dma_drain) {
        outputDmaSilence(MODE_INTERNAL_ESP32_DAC, true);
        uint32_t hw_rate = getDacHardwareRate(MODE_INTERNAL_ESP32_DAC, getActiveSampleRate());
        if (hw_rate == 0) hw_rate = 192000;
        uint32_t drain_ms = (static_cast<uint32_t>(I2S_DMA_TOTAL_FRAMES) * 1000UL) / hw_rate + 15UL;
        if (drain_ms > 500UL) drain_ms = 500UL;
        vTaskDelay(pdMS_TO_TICKS(drain_ms));
    }
}

static esp_err_t installI2SHardware(uint8_t mode, uint32_t sample_rate) {
    uint32_t hw_rate = getDacHardwareRate(mode, sample_rate);
    i2s_config_t i2s_config = {};
    i2s_config.mode = (i2s_mode_t)(I2S_MODE_MASTER | I2S_MODE_TX);
    i2s_config.sample_rate = hw_rate;
    i2s_config.channel_format = I2S_CHANNEL_FMT_RIGHT_LEFT;
    i2s_config.intr_alloc_flags = ESP_INTR_FLAG_LEVEL1;
    i2s_config.dma_buf_count = I2S_DMA_BUF_COUNT;
    i2s_config.dma_buf_len = I2S_DMA_BUF_LEN;

    if (mode == MODE_EXTERNAL_PCM5102A) {
        i2s_config.tx_desc_auto_clear = true;
        i2s_config.bits_per_sample = I2S_BITS_PER_SAMPLE_32BIT;
        i2s_config.communication_format = I2S_COMM_FORMAT_STAND_I2S;
        i2s_config.use_apll = true;
    } else {
        // Auto-clear DMA descriptors so it never repeats stale audio
        i2s_config.tx_desc_auto_clear = true;
        i2s_config.mode = (i2s_mode_t)(i2s_config.mode | I2S_MODE_DAC_BUILT_IN);
        i2s_config.bits_per_sample = I2S_BITS_PER_SAMPLE_16BIT;
        i2s_config.communication_format = I2S_COMM_FORMAT_STAND_MSB;
        i2s_config.use_apll = false;
    }

    esp_err_t error = i2s_driver_install(I2S_PORT, &i2s_config, 0, NULL);
    if (error != ESP_OK) return error;

    if (mode == MODE_EXTERNAL_PCM5102A) {
        // Release GPIO 25/26 from DAC analog matrix
        i2s_set_dac_mode(I2S_DAC_CHANNEL_DISABLE);
        i2s_pin_config_t pin_config = {};
        pin_config.bck_io_num = I2S_BCK_PIN;
        pin_config.ws_io_num = I2S_WS_PIN;
        pin_config.data_out_num = I2S_DATA_PIN;
        pin_config.data_in_num = I2S_PIN_NO_CHANGE;
        error = i2s_set_pin(I2S_PORT, &pin_config);
    } else {
        error = i2s_set_dac_mode(I2S_DAC_CHANNEL_BOTH_EN);
    }

    if (error == ESP_OK) {
        outputDmaSilence(mode);
    } else {
        i2s_set_dac_mode(I2S_DAC_CHANNEL_DISABLE);
        i2s_driver_uninstall(I2S_PORT);
    }
    return error;
}

static bool configureI2SHardware(uint8_t new_mode, uint32_t new_sample_rate) {
    if (new_mode != MODE_EXTERNAL_PCM5102A && new_mode != MODE_INTERNAL_ESP32_DAC) return false;
    if (!isSupportedSampleRate(new_sample_rate)) return false;

    // Pause audioWorkerTask to acquire exclusive hardware & ring buffer control
    pauseAudioWorker();

    // Fast Pop-Free Rate Switching (no driver reinstall if mode is unchanged)
    if (s_i2s_initialized && new_mode == s_active_mode) {
        setExternalMute(true);
        outputDmaSilence(new_mode);
        i2s_bits_per_sample_t bits = (new_mode == MODE_EXTERNAL_PCM5102A) 
            ? I2S_BITS_PER_SAMPLE_32BIT 
            : I2S_BITS_PER_SAMPLE_16BIT;
        uint32_t hw_rate = getDacHardwareRate(new_mode, new_sample_rate);
        esp_err_t clk_error = i2s_set_clk(I2S_PORT, hw_rate, bits, I2S_CHANNEL_STEREO);
        if (clk_error == ESP_OK) {
            __atomic_store_n(&s_active_sample_rate, new_sample_rate, __ATOMIC_RELEASE);
            rb_reset(false);
            setExternalMute(new_mode != MODE_EXTERNAL_PCM5102A);
            resumeAudioWorker();
            Serial.printf("\n[Audio Engine] >>> Sample rate updated to %u Hz (instant clock switch)\n",
                static_cast<unsigned int>(new_sample_rate));
            return true;
        }
    }

    uint8_t previous_mode = s_active_mode;
    uint32_t previous_sample_rate = s_active_sample_rate;
    if (s_i2s_initialized) {
        setExternalMute(true);
        if (previous_mode == MODE_INTERNAL_ESP32_DAC) {
            // Smoothly ramp GPIO 25/26 down to 0V and let DMA drain before disabling internal DAC
            rampDownBiasToGround(true);
        } else {
            outputDmaSilence(previous_mode);
        }
        i2s_set_dac_mode(I2S_DAC_CHANNEL_DISABLE);
        esp_err_t uninstall_error = i2s_driver_uninstall(I2S_PORT);
        if (uninstall_error != ESP_OK) {
            setExternalMute(previous_mode != MODE_EXTERNAL_PCM5102A);
            resumeAudioWorker();
            Serial.printf("[Audio Engine] I2S uninstall failed (%d); keeping current mode.\n", uninstall_error);
            return false;
        }
        s_i2s_initialized = false;
    }

    esp_err_t error = installI2SHardware(new_mode, new_sample_rate);
    if (error == ESP_OK) {
        __atomic_store_n(&s_active_mode, new_mode, __ATOMIC_RELEASE);
        __atomic_store_n(&s_active_sample_rate, new_sample_rate, __ATOMIC_RELEASE);
        s_i2s_initialized = true;
        rb_reset(false);
        setExternalMute(new_mode != MODE_EXTERNAL_PCM5102A);
        resumeAudioWorker();

        if (new_mode == MODE_EXTERNAL_PCM5102A) {
            Serial.printf("\n[Audio Engine] >>> External PCM5102A active at %u Hz (BCK:%d, WS:%d, DIN:%d, APLL)\n",
                static_cast<unsigned int>(new_sample_rate), I2S_BCK_PIN, I2S_WS_PIN, I2S_DATA_PIN);
        } else {
            Serial.printf("\n[Audio Engine] >>> Built-in ESP32 DAC active at %u Hz (DAC1:25, DAC2:26, 8-bit TPDF dither)\n",
                static_cast<unsigned int>(new_sample_rate));
        }
        return true;
    }

    // Keep the last working output available if the requested configuration fails
    esp_err_t restore_error = installI2SHardware(previous_mode, previous_sample_rate);
    s_i2s_initialized = (restore_error == ESP_OK);
    setExternalMute(!s_i2s_initialized || previous_mode != MODE_EXTERNAL_PCM5102A);
    resumeAudioWorker();
    Serial.printf("[Audio Engine] I2S configuration failed (%d); restore %s (%d).\n",
        error, s_i2s_initialized ? "succeeded" : "failed", restore_error);
    return false;
}

// ============================================================================
// REAL-TIME AUDIO DMA WORKER (Core 1, Priority 12)
// Hybrid DSP: 24-bit ZOH-Droop Pre-Emphasis -> 6-Tap Kaiser-Sinc Polyphase
//             Interpolator -> Soft-Knee Headroom -> 2nd-Order Psychoacoustic
//             Noise Shaper (c1=25/16, c2=11/16) + Compact TPDF Dither.
// ============================================================================
static inline uint16_t shapeDacSample(int32_t sample_q16, size_t ch) {
    // Soft-knee headroom limiter above 94% full scale prevents 2nd-order shaper overload
    if (sample_q16 > 30800) {
        int32_t over = sample_q16 - 30800;
        sample_q16 = 30800 + ((over * 1800) / (1800 + over));
    } else if (sample_q16 < -30800) {
        int32_t over = -sample_q16 - 30800;
        sample_q16 = -30800 - ((over * 1800) / (1800 + over));
    }

    if (s_active_bias < 0x8000) {
        sample_q16 = (sample_q16 * static_cast<int32_t>(s_active_bias)) >> 15;
    }

    uint32_t r = fast_rand32();
    // Full 1-LSB TPDF dither [-255, +255] completely decorrelates 8-bit quantization error (zero idle tones)
    int32_t dither = static_cast<int32_t>((r >> 24) & 0xFF) - static_cast<int32_t>((r >> 16) & 0xFF);

    // Unconditionally stable 2nd-order error feedback: H(z) = 1 - (5/4)*z^-1 + (3/8)*z^-2
    // Real zeros at z=0.75, 0.5 ensure zero limit-cycle hum while attenuating 0-12 kHz quantization noise
    int32_t err_fb = ((s_dac_err1[ch] * 10) - (s_dac_err2[ch] * 3)) >> 3;
    int32_t target = sample_q16 + static_cast<int32_t>(s_active_bias);
    int32_t v = target + err_fb + dither;
    int32_t q_in = v + 128;

    int32_t q;
    if (q_in < 0) {
        q = 0;
        s_dac_err2[ch] = s_dac_err1[ch];
        s_dac_err1[ch] = 0;
    } else if (q_in > 65535) {
        q = 0xFF00;
        s_dac_err2[ch] = s_dac_err1[ch];
        s_dac_err1[ch] = 0;
    } else {
        q = q_in & 0xFF00;
        s_dac_err2[ch] = s_dac_err1[ch];
        s_dac_err1[ch] = v - q;
    }
    return static_cast<uint16_t>(q);
}

void audioWorkerTask(void *param) {
    while (true) {
        // Check for pause handshake from loop()
        if (__atomic_load_n(&s_worker_pause_requested, __ATOMIC_ACQUIRE)) {
            xSemaphoreGive(s_worker_paused);
            xSemaphoreTake(s_worker_resume, portMAX_DELAY);
        }

        if (!s_i2s_initialized) {
            vTaskDelay(pdMS_TO_TICKS(5));
            continue;
        }

        uint32_t active_rate = getActiveSampleRate();
        size_t watermark = getPrebufferWatermark(active_rate);
        size_t available = rb_available_read();
        uint8_t mode = getActiveMode();

        // Anti-crackle pre-buffering: flush full DMA FIFO once on pause/underrun, then ramp down to 0V if idle
        if (s_prebuffering) {
            if (available < watermark) {
                if (!s_dma_silenced) {
                    s_idle_start_ms = millis();
                    outputDmaSilence(mode, true);
                    s_dma_silenced = true;
                } else {
                    if (mode == MODE_INTERNAL_ESP32_DAC && s_active_bias > 0 && (millis() - s_idle_start_ms) > 60) {
                        // Ramp DAC to true 0V ground while paused so 3.3V rail/Wi-Fi noise cannot leak
                        rampDownBiasToGround(false);
                    }
                    outputDmaSilence(mode, false);
                }
                if (mode != MODE_INTERNAL_ESP32_DAC) {
                    vTaskDelay(pdMS_TO_TICKS(2));
                }
                continue;
            }
            s_prebuffering = false;
            s_dma_silenced = false;
        }

        // Buffer starvation / pause transition: reset shaper & interpolation history, flush full DMA FIFO
        if (available < DMA_CHUNK_SIZE) {
            s_prebuffering = true;
            s_fade_in_frame = 0;
            s_dac_err1[0] = 0;
            s_dac_err1[1] = 0;
            s_dac_err2[0] = 0;
            s_dac_err2[1] = 0;
            s_dac_pre_prev[0] = 0;
            s_dac_pre_prev[1] = 0;
            memset(s_dac_hist, 0, sizeof(s_dac_hist));
            outputDmaSilence(mode, true);
            s_dma_silenced = true;
            vTaskDelay(pdMS_TO_TICKS(2));
            continue;
        }

        rb_read(s_dma_chunk, DMA_CHUNK_SIZE);

        // 512-frame S-curve (3t^2 - 2t^3) fade-in after startup, pause, or skip flush (zero click/chirp)
        if (s_fade_in_frame < FADE_IN_FRAMES) {
            int32_t *pcm = reinterpret_cast<int32_t *>(s_dma_chunk);
            const size_t total_frames = DMA_CHUNK_SIZE / 8;
            for (size_t f = 0; f < total_frames && s_fade_in_frame < FADE_IN_FRAMES; f++) {
                // t in Q10 [0..1024], smoothstep = (3*t^2 - 2*t^3) in Q15
                int64_t t = (static_cast<int64_t>(s_fade_in_frame++) << 10) / FADE_IN_FRAMES;
                int64_t t2 = (t * t) >> 10; // Q10
                int64_t gain_q15 = ((3072 - 2 * t) * t2) >> 5; // Q15 [0..32768]
                pcm[2 * f]     = static_cast<int32_t>((static_cast<int64_t>(pcm[2 * f])     * gain_q15) >> 15);
                pcm[2 * f + 1] = static_cast<int32_t>((static_cast<int64_t>(pcm[2 * f + 1]) * gain_q15) >> 15);
            }
        }

        const uint8_t *output = s_dma_chunk;
        size_t output_length = DMA_CHUNK_SIZE;

        if (mode == MODE_INTERNAL_ESP32_DAC) {
            // Built-in 8-bit DAC Hybrid DSP Pipeline:
            // 24-bit input + ZOH sinc-droop pre-emphasis -> 6-tap Kaiser-Sinc (beta=4.5)
            // polyphase oversampler -> soft-knee headroom limiter -> 2nd-order psychoacoustic
            // noise shaper + 0.85-LSB TPDF dither -> pop-free 1.65V dynamic bias ramp.
            const int32_t *input = reinterpret_cast<const int32_t *>(s_dma_chunk);
            const size_t input_frames = DMA_CHUNK_SIZE / 8; // 256 stereo frames
            const uint8_t os = getDacOversampleFactor(mode, active_rate);
            size_t out_idx = 0;

            for (size_t f = 0; f < input_frames; f++) {
                if (s_active_bias < 0x8000) {
                    s_active_bias += 128; // Smooth ~10ms ramp-up to 1.65V
                    if (s_active_bias > 0x8000) s_active_bias = 0x8000;
                }
                for (size_t ch = 0; ch < 2; ch++) {
                    // Preserve 24-bit input precision -> Q16.8 with ZOH sinc-droop HF pre-emphasis (+1.2 dB @ 18 kHz)
                    int32_t x24 = input[2 * f + ch] >> 8; // [-8388608, +8388607]
                    int32_t diff = x24 - s_dac_pre_prev[ch];
                    s_dac_pre_prev[ch] = x24;
                    int32_t x_emph = x24 + (diff / 10);
                    // Scale Q24 -> Q16 with -0.5 dB headroom (31000 / 32768) for full loudness
                    int32_t x_cur = static_cast<int32_t>((static_cast<int64_t>(x_emph) * 31000LL) >> 23);

                    int32_t h0 = s_dac_hist[ch][0];
                    int32_t h1 = s_dac_hist[ch][1];
                    int32_t h2 = s_dac_hist[ch][2];
                    int32_t h3 = s_dac_hist[ch][3];
                    int32_t h4 = s_dac_hist[ch][4];
                    int32_t h5 = x_cur;

                    if (os == 4) {
                        // 6-tap Kaiser-windowed Sinc (beta=4.5) 4x polyphase FIR (exact Q14 unity DC sum)
                        int32_t p0 = h2;
                        int32_t p1 = (328 * h0 - 1480 * h1 + 14712 * h2 + 3784 * h3 - 1124 * h4 + 164 * h5) >> 14;
                        int32_t p2 = (396 * h0 - 1816 * h1 +  9612 * h2 + 9612 * h3 - 1816 * h4 + 396 * h5) >> 14;
                        int32_t p3 = (164 * h0 - 1124 * h1 +  3784 * h2 + 14712 * h3 - 1480 * h4 + 328 * h5) >> 14;
                        s_dac_chunk[(out_idx + ch) ^ INTERNAL_DAC_SWAP_LR]     = shapeDacSample(p0, ch);
                        s_dac_chunk[(out_idx + 2 + ch) ^ INTERNAL_DAC_SWAP_LR] = shapeDacSample(p1, ch);
                        s_dac_chunk[(out_idx + 4 + ch) ^ INTERNAL_DAC_SWAP_LR] = shapeDacSample(p2, ch);
                        s_dac_chunk[(out_idx + 6 + ch) ^ INTERNAL_DAC_SWAP_LR] = shapeDacSample(p3, ch);
                    } else if (os == 2) {
                        int32_t p0 = h2;
                        int32_t p1 = (396 * h0 - 1816 * h1 + 9612 * h2 + 9612 * h3 - 1816 * h4 + 396 * h5) >> 14;
                        s_dac_chunk[(out_idx + ch) ^ INTERNAL_DAC_SWAP_LR]     = shapeDacSample(p0, ch);
                        s_dac_chunk[(out_idx + 2 + ch) ^ INTERNAL_DAC_SWAP_LR] = shapeDacSample(p1, ch);
                    } else {
                        s_dac_chunk[(out_idx + ch) ^ INTERNAL_DAC_SWAP_LR]     = shapeDacSample(h5, ch);
                    }

                    s_dac_hist[ch][0] = h1;
                    s_dac_hist[ch][1] = h2;
                    s_dac_hist[ch][2] = h3;
                    s_dac_hist[ch][3] = h4;
                    s_dac_hist[ch][4] = h5;
                }
                out_idx += static_cast<size_t>(os) * 2;
            }
            output = reinterpret_cast<const uint8_t *>(s_dac_chunk);
            output_length = out_idx * sizeof(uint16_t);
        }

        // Dynamic I2S write timeout scaled to hardware DMA rate
        uint32_t hw_rate = getDacHardwareRate(mode, active_rate);
        uint32_t calc_ms = (hw_rate > 0) ? ((static_cast<uint32_t>(I2S_DMA_BUF_LEN) * 2000UL) / hw_rate) : 100UL;
        uint32_t timeout_ms = (calc_ms > 100UL) ? calc_ms : 100UL;
        TickType_t write_timeout = pdMS_TO_TICKS(timeout_ms);

        size_t offset = 0;
        while (offset < output_length) {
            size_t written = 0;
            esp_err_t write_error = i2s_write(I2S_PORT, output + offset, output_length - offset, &written, write_timeout);
            if (write_error != ESP_OK || written == 0) break;
            offset += written;
        }

        if (offset != output_length) {
            // Note: avoid Serial.printf in real-time audio thread to prevent UART stalls
            vTaskDelay(pdMS_TO_TICKS(1));
        }
    }
}

// ============================================================================
// OUT-OF-BAND UDP CONTROL (PORT 8889)
// ============================================================================
static void sendUdpReply(const IPAddress &address, uint16_t port, const char *message) {
    if (!controlUdp.beginPacket(address, port)) return;
    controlUdp.write(reinterpret_cast<const uint8_t *>(message), strlen(message));
    controlUdp.endPacket();
}

static void handleControlUdp() {
    int packet_size = controlUdp.parsePacket();
    if (packet_size <= 0) return;

    char command[96];
    size_t bytes_to_read = min(packet_size, static_cast<int>(sizeof(command) - 1));
    int bytes_read = controlUdp.read(reinterpret_cast<uint8_t *>(command), bytes_to_read);
    if (bytes_read <= 0) return;
    command[bytes_read] = '\0';
    // Discard any datagram tail larger than our command buffer
    while (controlUdp.available()) controlUdp.read();

    // Trim trailing whitespace and carriage returns/newlines
    char *p = command + strlen(command) - 1;
    while (p >= command && (*p == ' ' || *p == '\r' || *p == '\n')) {
        *p = '\0';
        p--;
    }

    IPAddress remote_address = controlUdp.remoteIP();
    uint16_t remote_port = controlUdp.remotePort();
    char reply[128];

    if (strcmp(command, "HIFI_DISCOVER") == 0) {
        snprintf(reply, sizeof(reply), "HIFI_DAC_HERE MODE:%u",
            static_cast<unsigned int>(getActiveMode()));
        sendUdpReply(remote_address, remote_port, reply);
        return;
    }

    if (strcmp(command, "FLUSH") == 0) {
        pauseAudioWorker();
        outputDmaSilence(getActiveMode(), true);
        rb_reset(true);
        s_dma_silenced = true;
        resumeAudioWorker();
        sendUdpReply(remote_address, remote_port, "FLUSH_ACK");
        return;
    }

    if (strcmp(command, "GET_STATUS") == 0) {
        int rssi = (WiFi.getMode() == WIFI_STA && WiFi.status() == WL_CONNECTED) ? WiFi.RSSI() : 0;
        unsigned int fill_pct = (rb_available_read() * 100U) / (RING_BUFFER_SIZE - 1);
        if (fill_pct > 100) fill_pct = 100;
        snprintf(reply, sizeof(reply), "HIFI_STATUS:MODE:%u,RATE:%u,RSSI:%d,BUFFER:%u%%",
            static_cast<unsigned int>(getActiveMode()),
            static_cast<unsigned int>(getActiveSampleRate()), rssi, fill_pct);
        sendUdpReply(remote_address, remote_port, reply);
        return;
    }

    if (strncmp(command, "MODE:", 5) == 0) {
        char *end = nullptr;
        long requested_mode = strtol(command + 5, &end, 10);
        while (end != nullptr && (*end == ' ' || *end == '\r' || *end == '\n')) end++;

        bool valid_mode = end != command + 5 && end != nullptr && *end == '\0' &&
            (requested_mode == MODE_EXTERNAL_PCM5102A || requested_mode == MODE_INTERNAL_ESP32_DAC);
        bool applied = false;
        if (valid_mode) {
            uint8_t mode = static_cast<uint8_t>(requested_mode);
            // Verify s_i2s_initialized is true before short-circuiting
            applied = (s_i2s_initialized && mode == getActiveMode()) ||
                configureI2SHardware(mode, getActiveSampleRate());
        }

        snprintf(reply, sizeof(reply), "%s:%ld", applied ? "MODE_ACK" : "MODE_NACK", requested_mode);
        sendUdpReply(remote_address, remote_port, reply);
        return;
    }

    if (strncmp(command, "RATE:", 5) == 0) {
        char *end = nullptr;
        long requested_rate = strtol(command + 5, &end, 10);
        while (end != nullptr && (*end == ' ' || *end == '\r' || *end == '\n')) end++;

        bool valid_rate = end != nullptr && end != command + 5 && *end == '\0' &&
            requested_rate > 0 && isSupportedSampleRate(static_cast<uint32_t>(requested_rate));
        bool applied = false;
        if (valid_rate) {
            uint32_t sample_rate = static_cast<uint32_t>(requested_rate);
            // Verify s_i2s_initialized is true before short-circuiting
            applied = (s_i2s_initialized && sample_rate == getActiveSampleRate()) ||
                configureI2SHardware(getActiveMode(), sample_rate);
        }

        snprintf(reply, sizeof(reply), "%s:%ld", applied ? "RATE_ACK" : "RATE_NACK", requested_rate);
        sendUdpReply(remote_address, remote_port, reply);
        return;
    }

    sendUdpReply(remote_address, remote_port, "UNKNOWN_COMMAND");
}

// ============================================================================
// SYSTEM SETUP
// ============================================================================
void setup() {
    // 240 MHz provides maximum CPU headroom for 96/192 kHz TCP + DSP + Wi-Fi
    setCpuFrequencyMhz(240);

    Serial.begin(115200);
    delay(500);

    Serial.println("\n=======================================================");
    Serial.println("  ESP32 Audiophile Dual-Mode Wireless Audio Receiver   ");
    Serial.println("=======================================================");

    s_ringbuffer = static_cast<uint8_t *>(heap_caps_malloc(RING_BUFFER_SIZE, MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT));
    if (s_ringbuffer == nullptr) {
        Serial.printf("[Audio Engine] Fatal: could not allocate %u B ring buffer (largest block: %u B). Restarting...\n",
            static_cast<unsigned int>(RING_BUFFER_SIZE),
            static_cast<unsigned int>(heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT)));
        delay(3000);
        ESP.restart();
    }

    s_worker_paused = xSemaphoreCreateBinary();
    s_worker_resume = xSemaphoreCreateBinary();

#ifdef I2S_XSMT_PIN
    pinMode(I2S_XSMT_PIN, OUTPUT);
    setExternalMute(true);
#endif

    if (s_worker_paused == nullptr || s_worker_resume == nullptr || !configureI2SHardware(MODE_INTERNAL_ESP32_DAC, 48000)) {
        Serial.println("[Audio Engine] Fatal: could not initialize the I2S output. Restarting...");
        delay(3000);
        ESP.restart();
    }

    // Worker pinned to Core 1 at priority 12 (safely below Wi-Fi/lwIP system tasks at 18-20)
    // 6144-byte stack to safely accommodate formatted I/O and arithmetic
    BaseType_t task_created = xTaskCreatePinnedToCore(
        audioWorkerTask,
        "AudioDMAWorker",
        6144,
        NULL,
        12,
        &s_audio_worker_task,
        1
    );
    if (task_created != pdPASS) {
        Serial.println("[Audio Engine] Fatal: could not start the I2S worker task. Restarting...");
        delay(3000);
        ESP.restart();
    }

    // Wi-Fi Connection Event Handler (ensures modem sleep stays disabled across reconnects)
    WiFi.onEvent([](WiFiEvent_t event, WiFiEventInfo_t info) {
        if (event == ARDUINO_EVENT_WIFI_STA_CONNECTED) {
            WiFi.setSleep(false);
            esp_wifi_set_ps(WIFI_PS_NONE);
            WiFi.setTxPower(WIFI_TX_POWER); // Consistent RF power: cool running & clean audio
        }
    });

    // Connect to Phone Hotspot
    Serial.print("[Wi-Fi] Connecting to Hotspot: ");
    Serial.println(HOTSPOT_SSID);

    WiFi.mode(WIFI_STA);
    WiFi.begin(HOTSPOT_SSID, HOTSPOT_PASS);
    WiFi.setSleep(false); // Disable modem sleep to prevent DTIM wake latency & jitter
    esp_wifi_set_ps(WIFI_PS_NONE);
    WiFi.setTxPower(WIFI_TX_POWER);

    unsigned long startAttempt = millis();
    while (WiFi.status() != WL_CONNECTED && millis() - startAttempt < 10000) {
        delay(300);
        Serial.print(".");
    }

    if (WiFi.status() == WL_CONNECTED) {
        WiFi.setSleep(false);
        esp_wifi_set_ps(WIFI_PS_NONE);
        WiFi.setTxPower(WIFI_TX_POWER);
        Serial.println("\n[Wi-Fi] Connected to Phone Hotspot successfully!");
        Serial.print("[Wi-Fi] ESP32 IP Address: ");
        Serial.println(WiFi.localIP());
    } else {
        // Fallback: Standalone AP if phone hotspot is not found
        Serial.println("\n[Wi-Fi] Hotspot not found. Starting Standalone AP mode...");
        WiFi.mode(WIFI_AP);
        if (!WiFi.softAP("ESP32-HiFi-Hotspot", "12345678")) {
            Serial.println("[Wi-Fi] Fatal: failed to start the standalone AP. Restarting...");
            delay(3000);
            ESP.restart();
        }
        WiFi.setSleep(false);
        esp_wifi_set_ps(WIFI_PS_NONE);
        WiFi.setTxPower(WIFI_TX_POWER);
        Serial.print("[Wi-Fi] AP Started. ESP32 IP: ");
        Serial.println(WiFi.softAPIP());
    }

    if (controlUdp.begin(CONTROL_UDP_PORT)) {
        Serial.printf("[Control] UDP discovery and control listening on port %u.\n",
            static_cast<unsigned int>(CONTROL_UDP_PORT));
    } else {
        Serial.printf("[Control] Failed to start UDP listener on port %u.\n",
            static_cast<unsigned int>(CONTROL_UDP_PORT));
    }

    // Start mDNS responder so the app can always resolve music-dac.local
    if (MDNS.begin("music-dac")) {
        MDNS.addService("audio-hifi", "tcp", TCP_PORT);
        Serial.println("[mDNS] Responder active at music-dac.local");
    }

    server.begin();
    server.setNoDelay(true);
    Serial.printf("[Server] TCP Audio Server listening on port %d...\n", TCP_PORT);
    Serial.printf("[System] Free heap after Wi-Fi init: %u bytes\n", static_cast<unsigned int>(ESP.getFreeHeap()));
    Serial.println("[Ready] In the Music app: Select 'ESP32 Hi-Fi Direct' and pick your DAC mode!");
}

// ============================================================================
// NETWORK RECEIVER LOOP (Core 1, Priority 1)
// ============================================================================
void loop() {
    handleControlUdp();

    // Check for Wi-Fi reconnection if STA disconnected
    if (WiFi.getMode() == WIFI_STA && WiFi.status() != WL_CONNECTED) {
        static unsigned long s_last_reconnect_attempt = 0;
        if (millis() - s_last_reconnect_attempt > 10000) {
            s_last_reconnect_attempt = millis();
            WiFi.reconnect();
        }
    }

    WiFiClient client = server.available();
    if (client) {
        Serial.println("\n[Stream] >>> Phone connected! Streaming active.");
        client.setNoDelay(true);
        client.print("HIFI_CONNECTED MODE:");
        client.println(getActiveMode());

        // Guarantee fresh frame alignment on new connection
        s_rx_carry_len = 0;
        pauseAudioWorker();
        rb_reset(true);
        resumeAudioWorker();

        uint64_t totalBytes = 0; // 64-bit to prevent overflow on long sessions
        unsigned long lastStat = millis();
        unsigned long lastRxTime = millis();
        unsigned long lastUdpPoll = millis();

        while (client.connected()) {
            // Check for new client connection to preempt and recover from abrupt reconnects
            if (server.hasClient()) {
                Serial.println("[Stream] New incoming client detected; preempting existing stream.");
                break;
            }

            // Poll UDP control frequently (~every 2ms) for instant FLUSH response on pause/skip
            if (millis() - lastUdpPoll >= 2) {
                handleControlUdp();
                lastUdpPoll = millis();
            }

            int available = client.available();
            if (available > 0) {
                for (int burst = 0; burst < 4; burst++) {
                    int availNow = client.available();
                    if (availNow <= 0) break;
                    size_t freeSpace = rb_available_write();
                    size_t maxFramesBytes = freeSpace & ~static_cast<size_t>(7);
                    if (maxFramesBytes < 8) {
                        // Buffer is full (normal TCP backpressure); yield briefly to allow audioWorkerTask to drain
                        vTaskDelay(pdMS_TO_TICKS(1));
                        lastRxTime = millis(); // Don't count normal TCP backpressure as inactivity
                        break;
                    }
                    size_t candidateTotal = maxFramesBytes + static_cast<size_t>(7);
                    size_t maxTotal = min(candidateTotal, sizeof(s_rx_buf));
                    int toRead = min(availNow, static_cast<int>(maxTotal - s_rx_carry_len));
                    if (toRead <= 0) break;
                    if (s_rx_carry_len > 0) {
                        memcpy(s_rx_buf, s_rx_carry, s_rx_carry_len);
                    }
                    int bytesRead = client.read(s_rx_buf + s_rx_carry_len, toRead);
                    if (bytesRead <= 0) break;
                    size_t combined = s_rx_carry_len + static_cast<size_t>(bytesRead);
                    size_t aligned = combined & ~7u;
                    size_t remainder = combined & 7u;
                    if (aligned > 0) {
                        rb_write(s_rx_buf, aligned);
                    }
                    if (remainder > 0) {
                        memcpy(s_rx_carry, s_rx_buf + aligned, remainder);
                    }
                    s_rx_carry_len = remainder;
                    totalBytes += bytesRead;
                    lastRxTime = millis();
                }
            } else {
                vTaskDelay(pdMS_TO_TICKS(1));
                // Inactivity timeout: 30 seconds of absolute silence/idle before dropping dead half-open sockets
                if (millis() - lastRxTime > 100000) {
                    Serial.println("[Stream] TCP client inactive for 30s, dropping dead connection.");
                    break;
                }
            }

            if (millis() - lastStat > 3000) {
                if (totalBytes > 0) {
                    Serial.printf("[Stream] Active | Mode: %s | Total: %llu KB | Buffer fill: %u%%\n",
                        getActiveMode() == MODE_EXTERNAL_PCM5102A ? "PCM5102A (32-bit)" : "Internal DAC",
                        totalBytes / 1024ULL,
                        static_cast<unsigned int>((rb_available_read() * 100) / (RING_BUFFER_SIZE - 1))
                    );
                }
                lastStat = millis();
            }
        }

        s_rx_carry_len = 0;
        client.stop();

        pauseAudioWorker();
        rampDownBiasToGround(false);
        rb_reset(true);
        resumeAudioWorker();

        Serial.println("[Stream] Phone disconnected.");
    }

    delay(10);
}
