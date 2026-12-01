//! MS-RDPEA (`rdpsnd` static channel + `AUDIO_PLAYBACK_DVC` dynamic channel)
//! audio output and `INFO_REMOTECONSOLEAUDIO` ClientInfo flag glue (#890).
//!
//! Decodes negotiated wave streams (16-bit/8-bit PCM, IMA/Microsoft ADPCM,
//! G.711 A-law/µ-law) into interleaved signed 16-bit little-endian PCM via
//! [`ironrdp_rdpsnd::codec::AudioDecoder`] and forwards them to Kotlin's
//! non-blocking `AudioTrack` sink through [`crate::AudioCallback`].

use std::borrow::Cow;
use std::io::{self, Read, Write};
use std::sync::{Arc, Mutex, OnceLock, PoisonError, RwLock};
use std::time::{Duration, Instant};

use ironrdp_core::{decode, encode_vec, impl_as_any, Encode as _, ReadCursor};
use ironrdp_dvc::{DvcClientProcessor, DvcMessage, DvcProcessor};
use ironrdp_pdu::gcc::ChannelName;
use ironrdp_pdu::mcs;
use ironrdp_pdu::rdp::client_info::ClientInfoFlags;
use ironrdp_pdu::rdp::headers::BasicSecurityHeaderFlags;
use ironrdp_pdu::rdp::ClientInfoPdu;
use ironrdp_pdu::x224::X224;
use ironrdp_pdu::{pdu_other_err, PduResult};
use ironrdp_rdpsnd::client::{Clock, Rdpsnd, RdpsndClientHandler};
use ironrdp_rdpsnd::codec::AudioDecoder;
use ironrdp_rdpsnd::pdu::{
    self, AudioFormat, AudioFormatFlags, ClientAudioFormatPdu, ClientAudioOutputPdu, QualityMode,
    QualityModePdu, ServerAudioFormatPdu, ServerAudioOutputPdu, TrainingConfirmPdu, TrainingPdu,
    Version, VolumePdu, WaveConfirmPdu, WaveFormat,
};
use ironrdp_svc::{CompressionCondition, SvcClientProcessor, SvcMessage, SvcProcessor};
use log::{debug, info, warn};

pub(crate) const DVC_CHANNEL_NAME: &str = "AUDIO_PLAYBACK_DVC";
pub(crate) const LOSSY_DVC_CHANNEL_NAME: &str = "AUDIO_PLAYBACK_LOSSY_DVC";
/// SNDPROLOG (4 bytes) + TrainingPdu fixed fields (wTimeStamp 2B + wPackSize 2B).
const TRAINING_HEADER_BYTES: usize = 8;

/// Nominal Android `AudioTrack` ring-buffer latency added to `WaveConfirmPdu`
/// timestamps per MS-RDPEA 3.2.5.2.1.6 so the server paces audio emission.
const NOMINAL_PLAYBACK_LATENCY: Duration = Duration::from_millis(40);

static FALLBACK_FORMATS: &[AudioFormat] = &[
    AudioFormat {
        format: WaveFormat::PCM,
        n_channels: 2,
        n_samples_per_sec: 48_000,
        n_avg_bytes_per_sec: 48_000 * 4,
        n_block_align: 4,
        bits_per_sample: 16,
        data: None,
    },
    AudioFormat {
        format: WaveFormat::PCM,
        n_channels: 2,
        n_samples_per_sec: 44_100,
        n_avg_bytes_per_sec: 44_100 * 4,
        n_block_align: 4,
        bits_per_sample: 16,
        data: None,
    },
    AudioFormat {
        format: WaveFormat::PCM,
        n_channels: 2,
        n_samples_per_sec: 22_050,
        n_avg_bytes_per_sec: 22_050 * 4,
        n_block_align: 4,
        bits_per_sample: 16,
        data: None,
    },
    AudioFormat {
        format: WaveFormat::PCM,
        n_channels: 1,
        n_samples_per_sec: 44_100,
        n_avg_bytes_per_sec: 44_100 * 2,
        n_block_align: 2,
        bits_per_sample: 16,
        data: None,
    },
];

fn format_rank(fmt: &AudioFormat) -> u8 {
    match fmt.format {
        WaveFormat::PCM if fmt.bits_per_sample == 16 => {
            if fmt.n_channels == 2 && (fmt.n_samples_per_sec == 48_000 || fmt.n_samples_per_sec == 44_100) {
                0
            } else {
                1
            }
        }
        WaveFormat::DVI_ADPCM | WaveFormat::ADPCM => 2,
        WaveFormat::ALAW | WaveFormat::MULAW => 3,
        WaveFormat::PCM => 4,
        _ => 5,
    }
}

fn is_playable_on_android(fmt: &AudioFormat) -> bool {
    (1..=2).contains(&fmt.n_channels)
        && (8_000..=96_000).contains(&fmt.n_samples_per_sec)
        && AudioDecoder::supports(fmt)
}

/// Select and rank supported formats from the server's offered list.
pub(crate) fn select_preferred_formats(server_formats: &[AudioFormat]) -> Vec<AudioFormat> {
    let mut chosen: Vec<AudioFormat> = server_formats
        .iter()
        .filter(|fmt| is_playable_on_android(fmt))
        .cloned()
        .collect();
    chosen.sort_by_key(format_rank);
    chosen
}

pub(crate) struct HavenRdpsndHandler {
    state: Arc<RwLock<crate::SessionState>>,
    cached_decoder: Option<(AudioFormat, AudioDecoder)>,
    decode_buf: Vec<i16>,
}

impl core::fmt::Debug for HavenRdpsndHandler {
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        f.debug_struct("HavenRdpsndHandler")
            .field(
                "cached_format",
                &self.cached_decoder.as_ref().map(|(fmt, _)| fmt),
            )
            .finish_non_exhaustive()
    }
}

impl HavenRdpsndHandler {
    pub(crate) fn new(state: Arc<RwLock<crate::SessionState>>) -> Self {
        Self {
            state,
            cached_decoder: None,
            decode_buf: Vec::new(),
        }
    }

    fn callback(&self) -> Option<Arc<dyn crate::AudioCallback>> {
        self.state.read().ok().and_then(|s| s.audio_callback.clone())
    }
}

impl RdpsndClientHandler for HavenRdpsndHandler {
    fn get_flags(&self) -> AudioFormatFlags {
        AudioFormatFlags::VOLUME
    }

    fn get_formats(&self) -> &[AudioFormat] {
        FALLBACK_FORMATS
    }

    fn choose_formats(&self, server_formats: &[AudioFormat]) -> Vec<AudioFormat> {
        let chosen = select_preferred_formats(server_formats);
        info!(
            "RDPSND format negotiation: server offered {}, selected {} format(s)",
            server_formats.len(),
            chosen.len()
        );
        chosen
    }

    fn wave(&mut self, format: &AudioFormat, _ts: u32, data: Cow<'_, [u8]>) {
        if data.is_empty() {
            return;
        }
        let Some(cb) = self.callback() else {
            return;
        };

        let needs_rebuild = match &self.cached_decoder {
            Some((cached_fmt, _)) => cached_fmt != format,
            None => true,
        };
        if needs_rebuild {
            match AudioDecoder::new(format) {
                Ok(dec) => {
                    debug!(
                        "RDPSND initialized decoder: format={} rate={}Hz channels={}",
                        format.format, format.n_samples_per_sec, format.n_channels
                    );
                    self.cached_decoder = Some((format.clone(), dec));
                }
                Err(e) => {
                    warn!("RDPSND unsupported wave format {:?}: {e}", format.format);
                    return;
                }
            }
        }

        let (_, decoder) = self.cached_decoder.as_mut().expect("populated above");
        self.decode_buf.clear();
        if let Err(e) = decoder.decode(&data, &mut self.decode_buf) {
            warn!("RDPSND wave decode failed: {e}");
            if self.decode_buf.is_empty() {
                return;
            }
        }
        if self.decode_buf.is_empty() {
            return;
        }

        let mut pcm_s16le = Vec::with_capacity(self.decode_buf.len() * 2);
        for &sample in &self.decode_buf {
            pcm_s16le.extend_from_slice(&sample.to_le_bytes());
        }
        cb.on_audio_pcm(pcm_s16le, format.n_samples_per_sec, format.n_channels);
    }

    fn playback_latency(&self) -> Duration {
        NOMINAL_PLAYBACK_LATENCY
    }

    fn set_volume(&mut self, volume: VolumePdu) {
        if let Some(cb) = self.callback() {
            let left = f32::from(volume.volume_left) / 65535.0;
            let right = f32::from(volume.volume_right) / 65535.0;
            cb.on_audio_volume(left, right);
        }
    }

    fn set_pitch(&mut self, _pitch: ironrdp_rdpsnd::pdu::PitchPdu) {}

    fn close(&mut self) {
        self.cached_decoder = None;
        if let Some(cb) = self.callback() {
            cb.on_audio_close();
        }
    }
}

fn monotonic_clock() -> Clock {
    static EPOCH: OnceLock<Instant> = OnceLock::new();
    let epoch = *EPOCH.get_or_init(Instant::now);
    Box::new(move || epoch.elapsed())
}

#[derive(Debug, Copy, Clone, PartialEq, Eq)]
enum AudioState {
    Start,
    Ready,
    ExpectingWave,
}

#[derive(Debug, Clone)]
struct PendingWave {
    timestamp: u16,
    format_no: u16,
    block_no: u8,
    data_prefix: [u8; 4],
    audio_length: u16,
}

struct ReceivedWave {
    format_no: u16,
    timestamp: u16,
    block_no: u8,
    audio_timestamp: u32,
}

/// MS-RDPEA audio output state machine used for static `rdpsnd`,
/// `AUDIO_PLAYBACK_DVC`, and `AUDIO_PLAYBACK_LOSSY_DVC` (#910).
///
/// Works around two `ironrdp-rdpsnd 0.11.0` bugs that cause silence on Windows
/// 10/11 and GNOME Remote Desktop:
/// 1. `AudioOutputClient::process` entered `WaitingForTraining` after
///    `SNDC_FORMATS` and moved permanently to `Stop` if any non-`SNDC_TRAINING`
///    PDU arrived first (e.g. `SNDC_SETVOLUME` or `SNDC_WAVE2`), and ignored
///    lossy DVC waves until training completed. Here we enter `Ready` as soon
///    as formats are negotiated and still reply to `SNDC_TRAINING` whenever it
///    arrives.
/// 2. `AudioOutputClient::training_confirm` echoed `pdu.data.len()` instead of
///    the full `wPackSize` (`8 + data.len()` when non-empty; MS-RDPEA §2.2.3.2,
///    fixed upstream in `Devolutions/IronRDP#2294`).
///
/// Also logs protocol transitions via `log::` (wired to `android_logger`)
/// rather than `tracing::` so diagnostics reach `logcat`.
struct HavenAudioOutputClient {
    handler: Box<dyn RdpsndClientHandler>,
    quality_mode: QualityMode,
    state: AudioState,
    version: Option<Version>,
    client_formats: Vec<AudioFormat>,
    pending_wave: Option<PendingWave>,
    clock: Clock,
    channel_name: &'static str,
    waves_received: u64,
}

impl core::fmt::Debug for HavenAudioOutputClient {
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        f.debug_struct("HavenAudioOutputClient")
            .field("channel_name", &self.channel_name)
            .field("state", &self.state)
            .field("version", &self.version)
            .field("n_formats", &self.client_formats.len())
            .field("waves_received", &self.waves_received)
            .finish_non_exhaustive()
    }
}

impl HavenAudioOutputClient {
    fn new(handler: Box<dyn RdpsndClientHandler>, channel_name: &'static str) -> Self {
        Self {
            handler,
            quality_mode: QualityMode::High,
            state: AudioState::Start,
            version: None,
            client_formats: Vec::new(),
            pending_wave: None,
            clock: monotonic_clock(),
            channel_name,
            waves_received: 0,
        }
    }

    fn reset(&mut self) {
        self.handler.close();
        self.state = AudioState::Start;
        self.version = None;
        self.client_formats.clear();
        self.pending_wave = None;
        self.waves_received = 0;
    }

    fn training_confirm(&self, pdu: &TrainingPdu) -> PduResult<ClientAudioOutputPdu> {
        let raw_pack_size = if pdu.data.is_empty() {
            0usize
        } else {
            pdu.data
                .len()
                .checked_add(TRAINING_HEADER_BYTES)
                .ok_or_else(|| pdu_other_err!("TrainingPdu wPackSize overflow"))?
        };
        let pack_size = u16::try_from(raw_pack_size)
            .map_err(|_| pdu_other_err!("TrainingPdu wPackSize exceeds u16"))?;
        info!(
            "RDPSND [{}] Training ts={} data={}B -> confirm wPackSize={}",
            self.channel_name,
            pdu.timestamp,
            pdu.data.len(),
            pack_size
        );
        Ok(ClientAudioOutputPdu::TrainingConfirm(TrainingConfirmPdu {
            timestamp: pdu.timestamp,
            pack_size,
        }))
    }

    fn begin_format_negotiation(
        &mut self,
        af: ServerAudioFormatPdu,
    ) -> PduResult<Vec<ClientAudioOutputPdu>> {
        self.handler.close();
        self.pending_wave = None;
        self.waves_received = 0;
        self.version = Some(af.version);

        let chosen = self.handler.choose_formats(&af.formats);
        let formats = pdu::retain_offered(chosen, &af.formats);
        info!(
            "RDPSND [{}] negotiated version={:?}: advertising {} of {} server format(s)",
            self.channel_name,
            af.version,
            formats.len(),
            af.formats.len()
        );
        self.client_formats = formats.clone();
        self.state = AudioState::Ready;

        let mut replies = vec![ClientAudioOutputPdu::AudioFormat(ClientAudioFormatPdu {
            version: af.version,
            flags: self.handler.get_flags() | AudioFormatFlags::ALIVE,
            formats,
            volume_left: 0xFFFF,
            volume_right: 0xFFFF,
            pitch: 0x0001_0000,
            dgram_port: 0,
        })];
        if af.version >= Version::V6 {
            replies.push(ClientAudioOutputPdu::QualityMode(QualityModePdu {
                quality_mode: self.quality_mode,
            }));
        }
        Ok(replies)
    }

    fn play(&mut self, format_no: u16, audio_timestamp: u32, data: Cow<'_, [u8]>) {
        match self.client_formats.get(usize::from(format_no)) {
            Some(format) => {
                if self.waves_received == 0 {
                    info!(
                        "RDPSND [{}] first wave block: format={} {}Hz {}ch ({}B)",
                        self.channel_name,
                        format.format,
                        format.n_samples_per_sec,
                        format.n_channels,
                        data.len()
                    );
                }
                self.waves_received = self.waves_received.saturating_add(1);
                self.handler.wave(format, audio_timestamp, data);
            }
            None => warn!(
                "RDPSND [{}] ignoring wave with out-of-range format_no={} (negotiated {})",
                self.channel_name,
                format_no,
                self.client_formats.len()
            ),
        }
    }

    fn play_and_confirm(
        &mut self,
        arrival: Duration,
        wave: ReceivedWave,
        data: Option<Cow<'_, [u8]>>,
    ) -> Vec<ClientAudioOutputPdu> {
        if let Some(data) = data {
            self.play(wave.format_no, wave.audio_timestamp, data);
        }
        let held = (self.clock)().saturating_sub(arrival);
        let delay = held.saturating_add(self.handler.playback_latency());
        let delay_ms = u16::try_from(delay.as_millis() % 0x1_0000).unwrap_or(u16::MAX);
        vec![ClientAudioOutputPdu::WaveConfirm(WaveConfirmPdu {
            timestamp: wave.timestamp.wrapping_add(delay_ms),
            block_no: wave.block_no,
        })]
    }

    fn finish_pending_wave(
        &mut self,
        arrival: Duration,
        wave_payload: &[u8],
    ) -> PduResult<Vec<ClientAudioOutputPdu>> {
        let Some(pending) = self.pending_wave.take() else {
            warn!(
                "RDPSND [{}] received Wave payload without pending WaveInfo",
                self.channel_name
            );
            self.state = AudioState::Ready;
            return Ok(Vec::new());
        };
        self.state = AudioState::Ready;

        let expected_len = usize::from(pending.audio_length);
        let data = if expected_len <= wave_payload.len() && expected_len >= 4 {
            let remaining = &wave_payload[4..expected_len];
            let mut combined = Vec::with_capacity(expected_len);
            combined.extend_from_slice(&pending.data_prefix);
            combined.extend_from_slice(remaining);
            Some(Cow::Owned(combined))
        } else {
            warn!(
                "RDPSND [{}] Wave payload {}B shorter than expected {}B; confirming without playback",
                self.channel_name,
                wave_payload.len(),
                expected_len
            );
            None
        };

        Ok(self.play_and_confirm(
            arrival,
            ReceivedWave {
                format_no: pending.format_no,
                timestamp: pending.timestamp,
                block_no: pending.block_no,
                audio_timestamp: u32::from(pending.timestamp),
            },
            data,
        ))
    }

    fn process(&mut self, payload: &[u8]) -> PduResult<Vec<ClientAudioOutputPdu>> {
        let arrival = (self.clock)();

        if self.state == AudioState::ExpectingWave {
            return self.finish_pending_wave(arrival, payload);
        }

        let pdu = match ironrdp_core::Decode::decode(&mut ReadCursor::new(payload)) {
            Ok(pdu) => pdu,
            Err(err) => {
                warn!(
                    "RDPSND [{}] ignoring malformed PDU ({}B, msg_type={:?}): {}",
                    self.channel_name,
                    payload.len(),
                    payload.first(),
                    err
                );
                return Ok(Vec::new());
            }
        };

        if let ServerAudioOutputPdu::AudioFormat(af) = pdu {
            return self.begin_format_negotiation(af);
        }

        if self.state != AudioState::Ready {
            warn!(
                "RDPSND [{}] ignoring {:?} before initial format negotiation",
                self.channel_name, pdu
            );
            return Ok(Vec::new());
        }

        match pdu {
            ServerAudioOutputPdu::AudioFormat(_) => unreachable!("handled above"),
            ServerAudioOutputPdu::Training(training) => Ok(vec![self.training_confirm(&training)?]),
            ServerAudioOutputPdu::Wave(wave) => {
                self.pending_wave = Some(PendingWave {
                    timestamp: wave.timestamp,
                    format_no: wave.format_no,
                    block_no: wave.block_no,
                    data_prefix: wave.data_prefix,
                    audio_length: wave.audio_length,
                });
                self.state = AudioState::ExpectingWave;

                let header_and_info = 4usize.saturating_add(wave.size());
                if payload.len() > header_and_info {
                    return self.finish_pending_wave(arrival, &payload[header_and_info..]);
                }
                Ok(Vec::new())
            }
            ServerAudioOutputPdu::Wave2(wave2) => Ok(self.play_and_confirm(
                arrival,
                ReceivedWave {
                    format_no: wave2.format_no,
                    timestamp: wave2.timestamp,
                    block_no: wave2.block_no,
                    audio_timestamp: wave2.audio_timestamp,
                },
                Some(wave2.data),
            )),
            ServerAudioOutputPdu::Volume(vol) => {
                debug!(
                    "RDPSND [{}] SetVolume left={} right={}",
                    self.channel_name, vol.volume_left, vol.volume_right
                );
                self.handler.set_volume(vol);
                Ok(Vec::new())
            }
            ServerAudioOutputPdu::Pitch(pitch) => {
                self.handler.set_pitch(pitch);
                Ok(Vec::new())
            }
            ServerAudioOutputPdu::Close => {
                debug!("RDPSND [{}] Close", self.channel_name);
                self.handler.close();
                Ok(Vec::new())
            }
            ServerAudioOutputPdu::CryptKey(_) => Ok(Vec::new()),
            ServerAudioOutputPdu::WaveEncrypt(_) => {
                warn!("RDPSND [{}] ignoring unsupported WaveEncrypt PDU", self.channel_name);
                Ok(Vec::new())
            }
        }
    }

    fn process_lossy(&mut self, payload: &[u8]) -> PduResult<Vec<ClientAudioOutputPdu>> {
        if self.state != AudioState::Ready {
            debug!(
                "RDPSND [{}] ignoring lossy wave before format negotiation",
                LOSSY_DVC_CHANNEL_NAME
            );
            return Ok(Vec::new());
        }
        match ironrdp_core::Decode::decode(&mut ReadCursor::new(payload)) {
            Ok(ServerAudioOutputPdu::Wave2(wave2)) => {
                self.play(wave2.format_no, wave2.audio_timestamp, wave2.data);
                Ok(Vec::new())
            }
            Ok(other) => {
                debug!(
                    "RDPSND [{}] ignoring non-Wave2 PDU {:?} on lossy channel",
                    LOSSY_DVC_CHANNEL_NAME, other
                );
                Ok(Vec::new())
            }
            Err(err) => {
                warn!(
                    "RDPSND [{}] ignoring malformed lossy PDU ({}B): {}",
                    LOSSY_DVC_CHANNEL_NAME,
                    payload.len(),
                    err
                );
                Ok(Vec::new())
            }
        }
    }
}

impl Drop for HavenAudioOutputClient {
    fn drop(&mut self) {
        self.handler.close();
    }
}

#[derive(Debug)]
pub(crate) struct HavenRdpsndSvc {
    inner: HavenAudioOutputClient,
}

impl_as_any!(HavenRdpsndSvc);

impl SvcProcessor for HavenRdpsndSvc {
    fn channel_name(&self) -> ChannelName {
        Rdpsnd::NAME
    }

    fn compression_condition(&self) -> CompressionCondition {
        CompressionCondition::Never
    }

    fn process(&mut self, payload: &[u8]) -> PduResult<Vec<SvcMessage>> {
        Ok(self
            .inner
            .process(payload)?
            .into_iter()
            .map(SvcMessage::from)
            .collect())
    }
}

impl SvcClientProcessor for HavenRdpsndSvc {}

#[derive(Debug, Clone)]
pub(crate) struct HavenRdpsndDvcState {
    inner: Arc<Mutex<HavenAudioOutputClient>>,
}

impl HavenRdpsndDvcState {
    pub(crate) fn channel(&self) -> HavenRdpsndDvc {
        HavenRdpsndDvc {
            state: self.clone(),
            lossy: false,
        }
    }

    pub(crate) fn lossy_channel(&self) -> HavenRdpsndDvc {
        HavenRdpsndDvc {
            state: self.clone(),
            lossy: true,
        }
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, HavenAudioOutputClient> {
        self.inner.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

#[derive(Debug)]
pub(crate) struct HavenRdpsndDvc {
    state: HavenRdpsndDvcState,
    lossy: bool,
}

impl HavenRdpsndDvc {
    fn name(&self) -> &'static str {
        if self.lossy {
            LOSSY_DVC_CHANNEL_NAME
        } else {
            DVC_CHANNEL_NAME
        }
    }
}

impl_as_any!(HavenRdpsndDvc);

impl DvcProcessor for HavenRdpsndDvc {
    fn channel_name(&self) -> &str {
        self.name()
    }

    fn start(&mut self, channel_id: u32) -> PduResult<Vec<DvcMessage>> {
        info!("RDPSND DVC started: {} (channel_id={})", self.name(), channel_id);
        if !self.lossy {
            self.state.lock().reset();
        }
        Ok(Vec::new())
    }

    fn process(&mut self, _channel_id: u32, payload: &[u8]) -> PduResult<Vec<DvcMessage>> {
        let mut state = self.state.lock();
        let replies = if self.lossy {
            state.process_lossy(payload)?
        } else {
            state.process(payload)?
        };
        Ok(replies
            .into_iter()
            .map(|pdu| -> DvcMessage { Box::new(pdu) })
            .collect())
    }

    fn close(&mut self, channel_id: u32) {
        debug!("RDPSND DVC closed: {} (channel_id={})", self.name(), channel_id);
        if !self.lossy {
            self.state.lock().reset();
        }
    }
}

impl DvcClientProcessor for HavenRdpsndDvc {}

pub(crate) fn new_static_client(state: Arc<RwLock<crate::SessionState>>) -> HavenRdpsndSvc {
    HavenRdpsndSvc {
        inner: HavenAudioOutputClient::new(Box::new(HavenRdpsndHandler::new(state)), "RDPSND"),
    }
}

/// No-op static `rdpsnd` channel required alongside `rdpdr` when audio playback
/// on this device is not active (`[MS-RDPEFS] Appendix A<1>`).
pub(crate) fn new_noop_static_client() -> Rdpsnd {
    Rdpsnd::new(Box::new(ironrdp_rdpsnd::client::NoopRdpsndBackend))
}

pub(crate) fn new_dvc_state(state: Arc<RwLock<crate::SessionState>>) -> HavenRdpsndDvcState {
    HavenRdpsndDvcState {
        inner: Arc::new(Mutex::new(HavenAudioOutputClient::new(
            Box::new(HavenRdpsndHandler::new(state)),
            DVC_CHANNEL_NAME,
        ))),
    }
}

/// Register `AUDIO_PLAYBACK_DVC` and `AUDIO_PLAYBACK_LOSSY_DVC` through DVC
/// factories so Windows can close and reopen the audio channels across logon,
/// unlock, or audio service restarts without hitting `OnceListener` `NO_LISTENER`
/// rejections in `ironrdp-dvc 0.10`.
pub(crate) fn attach_to_drdynvc(
    drdynvc: ironrdp_dvc::DrdynvcClient,
    state: Arc<RwLock<crate::SessionState>>,
) -> ironrdp_dvc::DrdynvcClient {
    let audio_dvc = new_dvc_state(state);
    let audio_dvc_lossy = audio_dvc.clone();
    drdynvc
        .with_dynamic_channel_factory(DVC_CHANNEL_NAME, move || audio_dvc.channel())
        .with_dynamic_channel_factory(LOSSY_DVC_CHANNEL_NAME, move || {
            audio_dvc_lossy.lossy_channel()
        })
}

/// If `frame` is an X.224 `SendDataRequest` carrying an RDP `ClientInfoPdu`
/// (`BasicSecurityHeaderFlags::INFO_PKT`), set `INFO_REMOTECONSOLEAUDIO`
/// (`0x00002000`) and clear `INFO_NOAUDIOPLAYBACK`, returning the re-encoded
/// X.224 frame. Returns `None` for any other handshake PDU.
pub(crate) fn patch_client_info_remote_console_audio(frame: &[u8]) -> Option<Vec<u8>> {
    let X224(sdr) = decode::<X224<mcs::SendDataRequest<'_>>>(frame).ok()?;
    let mut info_pdu = decode::<ClientInfoPdu>(sdr.user_data.as_ref()).ok()?;
    if !info_pdu
        .security_header
        .flags
        .contains(BasicSecurityHeaderFlags::INFO_PKT)
    {
        return None;
    }

    info_pdu
        .client_info
        .flags
        .insert(ClientInfoFlags::REMOTE_CONSOLE_AUDIO);
    info_pdu
        .client_info
        .flags
        .remove(ClientInfoFlags::NO_AUDIO_PLAYBACK);

    let user_data = encode_vec(&info_pdu).ok()?;
    let patched_sdr = mcs::SendDataRequest {
        initiator_id: sdr.initiator_id,
        channel_id: sdr.channel_id,
        user_data: Cow::Owned(user_data),
    };
    encode_vec(&X224(patched_sdr)).ok()
}

/// Handshake transport wrapper that optionally patches the single outgoing
/// `ClientInfoPdu` with `INFO_REMOTECONSOLEAUDIO` (`RdpAudioMode::PlayOnServer`),
/// then disarms itself for the remainder of `connect_finalize`.
pub(crate) struct HandshakeAudioStream<S> {
    inner: S,
    patch_remote_console_audio: bool,
}

impl<S> HandshakeAudioStream<S> {
    pub(crate) fn new(inner: S, patch_remote_console_audio: bool) -> Self {
        Self {
            inner,
            patch_remote_console_audio,
        }
    }

    pub(crate) fn into_inner(self) -> S {
        self.inner
    }
}

impl<S: Read> Read for HandshakeAudioStream<S> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.inner.read(buf)
    }
}

impl<S: Write> Write for HandshakeAudioStream<S> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.inner.write(buf)
    }

    fn write_all(&mut self, buf: &[u8]) -> io::Result<()> {
        if self.patch_remote_console_audio {
            if let Some(patched) = patch_client_info_remote_console_audio(buf) {
                self.patch_remote_console_audio = false;
                info!("Set INFO_REMOTECONSOLEAUDIO on outgoing ClientInfoPdu");
                return self.inner.write_all(&patched);
            }
        }
        self.inner.write_all(buf)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use ironrdp_dvc::DvcProcessor;
    use ironrdp_pdu::rdp::headers::BasicSecurityHeader;
    use ironrdp_rdpsnd::pdu::{
        ClientAudioOutputPdu, ServerAudioFormatPdu, ServerAudioOutputPdu, TrainingPdu, Version,
        Wave2Pdu,
    };
    use ironrdp_svc::SvcProcessor;
    use std::sync::Mutex;

    #[derive(Default)]
    struct RecordedAudio {
        pcm_chunks: Vec<(Vec<u8>, u32, u16)>,
        volumes: Vec<(f32, f32)>,
        closes: usize,
    }

    struct MockAudioCb(Mutex<RecordedAudio>);

    impl crate::AudioCallback for MockAudioCb {
        fn on_audio_pcm(&self, pcm_s16le: Vec<u8>, sample_rate: u32, channels: u16) {
            self.0
                .lock()
                .unwrap()
                .pcm_chunks
                .push((pcm_s16le, sample_rate, channels));
        }

        fn on_audio_volume(&self, left: f32, right: f32) {
            self.0.lock().unwrap().volumes.push((left, right));
        }

        fn on_audio_close(&self) {
            self.0.lock().unwrap().closes += 1;
        }
    }

    fn state_with_cb(cb: Arc<MockAudioCb>) -> Arc<RwLock<crate::SessionState>> {
        Arc::new(RwLock::new(crate::SessionState {
            connected: true,
            framebuffer: None,
            dirty_rects: Vec::new(),
            frame_callback: None,
            clipboard_callback: None,
            audio_callback: Some(cb),
            drive_callback: None,
            camera_callback: None,
            mic_callback: None,
            session_callback: None,
            pointer_callback: None,
            avc_decoder: None,
            shutdown: false,
            perf_log: Vec::new(),
        }))
    }

    #[test]
    fn choose_formats_filters_unsupported_and_ranks_16bit_pcm_first() {
        let aac = AudioFormat {
            format: WaveFormat::AAC_MS,
            n_channels: 2,
            n_samples_per_sec: 48_000,
            n_avg_bytes_per_sec: 24_000,
            n_block_align: 1,
            bits_per_sample: 0,
            data: Some(vec![0; 12]),
        };
        let surround_pcm = AudioFormat {
            format: WaveFormat::PCM,
            n_channels: 6,
            n_samples_per_sec: 48_000,
            n_avg_bytes_per_sec: 48_000 * 12,
            n_block_align: 12,
            bits_per_sample: 16,
            data: None,
        };
        let alaw = ironrdp_rdpsnd::codec::alaw_format(2, 22_050);
        let pcm16_44k = FALLBACK_FORMATS[1].clone();
        let pcm8 = AudioFormat {
            format: WaveFormat::PCM,
            n_channels: 2,
            n_samples_per_sec: 22_050,
            n_avg_bytes_per_sec: 44_100,
            n_block_align: 2,
            bits_per_sample: 8,
            data: None,
        };

        let chosen = select_preferred_formats(&[aac, surround_pcm, pcm8.clone(), alaw.clone(), pcm16_44k.clone()]);
        assert_eq!(chosen, vec![pcm16_44k, alaw, pcm8]);
    }

    #[test]
    fn static_rdpsnd_handshake_and_wave2_decode_deliver_s16le_pcm_and_volume() {
        let cb = Arc::new(MockAudioCb(Mutex::new(RecordedAudio::default())));
        let mut rdpsnd = new_static_client(state_with_cb(Arc::clone(&cb)));

        let srv_fmt = ServerAudioOutputPdu::AudioFormat(ServerAudioFormatPdu {
            version: Version::V8,
            formats: vec![FALLBACK_FORMATS[0].clone()],
        });
        let replies = rdpsnd
            .process(&encode_vec(&srv_fmt).expect("encode srv_fmt"))
            .expect("process srv_fmt");
        assert_eq!(replies.len(), 2, "expected ClientAudioFormat + QualityMode");

        let training = ServerAudioOutputPdu::Training(TrainingPdu {
            timestamp: 123,
            data: vec![0u8; 16],
        });
        let train_replies = rdpsnd
            .process(&encode_vec(&training).expect("encode training"))
            .expect("process training");
        assert_eq!(train_replies.len(), 1);
        let confirm = decode::<ClientAudioOutputPdu>(
            &train_replies[0].encode_unframed_pdu().expect("encode confirm"),
        )
        .expect("decode confirm");
        assert!(matches!(confirm, ClientAudioOutputPdu::TrainingConfirm(_)));

        // Send 2 stereo frames of 16-bit PCM: [1000, -1000, 2000, -2000].
        let samples: [i16; 4] = [1000, -1000, 2000, -2000];
        let raw: Vec<u8> = samples.iter().flat_map(|s| s.to_le_bytes()).collect();
        let wave2 = ServerAudioOutputPdu::Wave2(Wave2Pdu {
            timestamp: 500,
            format_no: 0,
            block_no: 7,
            audio_timestamp: 9000,
            data: Cow::Borrowed(&raw),
        });
        let wave_replies = rdpsnd
            .process(&encode_vec(&wave2).expect("encode wave2"))
            .expect("process wave2");
        assert_eq!(wave_replies.len(), 1);
        let wave_confirm = decode::<ClientAudioOutputPdu>(
            &wave_replies[0].encode_unframed_pdu().expect("encode wave confirm"),
        )
        .expect("decode wave confirm");
        assert!(matches!(
            wave_confirm,
            ClientAudioOutputPdu::WaveConfirm(ref c) if c.block_no == 7 && c.timestamp >= 540
        ));

        let vol = ServerAudioOutputPdu::Volume(VolumePdu {
            volume_left: 0x8000,
            volume_right: 0xFFFF,
        });
        let _ = rdpsnd.process(&encode_vec(&vol).unwrap()).unwrap();
        let _ = rdpsnd
            .process(&encode_vec(&ServerAudioOutputPdu::Close).unwrap())
            .unwrap();

        // Notice `begin_format_negotiation` calls `handler.close()` once on
        // format setup and `ServerAudioOutputPdu::Close` calls it once more.
        let rec = cb.0.lock().unwrap();
        assert_eq!(rec.pcm_chunks.len(), 1);
        assert_eq!(rec.pcm_chunks[0], (raw, 48_000, 2));
        assert_eq!(rec.volumes.len(), 1);
        assert!((rec.volumes[0].0 - (32768.0 / 65535.0)).abs() < 1e-4);
        assert!((rec.volumes[0].1 - 1.0).abs() < 1e-6);
        assert!(rec.closes >= 1);
    }

    #[test]
    fn dvc_rdpsnd_plays_reliable_and_lossy_wave2_blocks() {
        let cb = Arc::new(MockAudioCb(Mutex::new(RecordedAudio::default())));
        let dvc_state = new_dvc_state(state_with_cb(Arc::clone(&cb)));
        let mut reliable = dvc_state.channel();
        let mut lossy = dvc_state.lossy_channel();

        reliable.start(1).unwrap();
        lossy.start(2).unwrap();

        let srv_fmt = ServerAudioOutputPdu::AudioFormat(ServerAudioFormatPdu {
            version: Version::V8,
            formats: vec![FALLBACK_FORMATS[1].clone()],
        });
        let _ = reliable
            .process(1, &encode_vec(&srv_fmt).unwrap())
            .expect("dvc format");
        let training = ServerAudioOutputPdu::Training(TrainingPdu {
            timestamp: 10,
            data: Vec::new(),
        });
        let _ = reliable
            .process(1, &encode_vec(&training).unwrap())
            .expect("dvc training");

        let raw: Vec<u8> = [512i16, -512i16].iter().flat_map(|s| s.to_le_bytes()).collect();
        let wave2 = ServerAudioOutputPdu::Wave2(Wave2Pdu {
            timestamp: 20,
            format_no: 0,
            block_no: 1,
            audio_timestamp: 100,
            data: Cow::Borrowed(&raw),
        });
        let lossy_replies = lossy
            .process(2, &encode_vec(&wave2).unwrap())
            .expect("lossy wave2");
        assert!(lossy_replies.is_empty(), "lossy DVC does not confirm waves");

        let rec = cb.0.lock().unwrap();
        assert_eq!(rec.pcm_chunks, vec![(raw, 44_100, 2)]);
    }

    #[test]
    fn training_confirm_echoes_full_wire_wpacksize_for_windows_and_freerdp() {
        let cb = Arc::new(MockAudioCb(Mutex::new(RecordedAudio::default())));
        let mut rdpsnd = new_static_client(state_with_cb(Arc::clone(&cb)));

        let srv_fmt = ServerAudioOutputPdu::AudioFormat(ServerAudioFormatPdu {
            version: Version::V8,
            formats: vec![FALLBACK_FORMATS[0].clone()],
        });
        rdpsnd.process(&encode_vec(&srv_fmt).unwrap()).unwrap();

        // Both Windows (BodySize=4+1016, wPackSize=1024) and FreeRDP (BodySize=4+1024, wPackSize=1024)
        // must receive TrainingConfirm with wPackSize=1024 (MS-RDPEA §2.2.3.2 / IronRDP#2294).
        for data_len in [1016u16, 1024u16] {
            let mut training = vec![0x06, 0x00]; // SNDC_TRAINING, bPad
            training.extend_from_slice(&(4u16 + data_len).to_le_bytes()); // BodySize
            training.extend_from_slice(&0x1234u16.to_le_bytes()); // wTimeStamp
            training.extend_from_slice(&1024u16.to_le_bytes()); // wPackSize
            training.extend(std::iter::repeat_n(0u8, usize::from(data_len)));

            let replies = rdpsnd.process(&training).unwrap();
            assert_eq!(replies.len(), 1);
            let confirm = decode::<ClientAudioOutputPdu>(
                &replies[0].encode_unframed_pdu().unwrap(),
            )
            .unwrap();
            assert_eq!(
                confirm,
                ClientAudioOutputPdu::TrainingConfirm(TrainingConfirmPdu {
                    timestamp: 0x1234,
                    pack_size: 1024,
                })
            );
        }

        // Empty training packet (wPackSize=0) must still echo 0.
        let empty_training = ServerAudioOutputPdu::Training(TrainingPdu {
            timestamp: 0x5678,
            data: Vec::new(),
        });
        let empty_replies = rdpsnd.process(&encode_vec(&empty_training).unwrap()).unwrap();
        let empty_confirm = decode::<ClientAudioOutputPdu>(
            &empty_replies[0].encode_unframed_pdu().unwrap(),
        )
        .unwrap();
        assert_eq!(
            empty_confirm,
            ClientAudioOutputPdu::TrainingConfirm(TrainingConfirmPdu {
                timestamp: 0x5678,
                pack_size: 0,
            })
        );
    }

    #[test]
    fn dvc_plays_wave2_and_volume_without_training_pdu() {
        let cb = Arc::new(MockAudioCb(Mutex::new(RecordedAudio::default())));
        let dvc_state = new_dvc_state(state_with_cb(Arc::clone(&cb)));
        let mut reliable = dvc_state.channel();
        let mut lossy = dvc_state.lossy_channel();

        reliable.start(1).unwrap();
        lossy.start(2).unwrap();

        // Negotiate formats only — NO SNDC_TRAINING sent (#910 Windows 10 DVC path).
        let srv_fmt = ServerAudioOutputPdu::AudioFormat(ServerAudioFormatPdu {
            version: Version::V8,
            formats: vec![FALLBACK_FORMATS[0].clone()],
        });
        let replies = reliable.process(1, &encode_vec(&srv_fmt).unwrap()).unwrap();
        assert_eq!(replies.len(), 2);

        let vol = ServerAudioOutputPdu::Volume(VolumePdu {
            volume_left: 0xF5C2,
            volume_right: 0xF5C2,
        });
        reliable.process(1, &encode_vec(&vol).unwrap()).unwrap();

        let raw1: Vec<u8> = [256i16, -256i16].iter().flat_map(|s| s.to_le_bytes()).collect();
        let wave_rel = ServerAudioOutputPdu::Wave2(Wave2Pdu {
            timestamp: 30,
            format_no: 0,
            block_no: 1,
            audio_timestamp: 1000,
            data: Cow::Borrowed(&raw1),
        });
        let rel_replies = reliable.process(1, &encode_vec(&wave_rel).unwrap()).unwrap();
        assert_eq!(rel_replies.len(), 1, "reliable DVC confirms Wave2");

        let raw2: Vec<u8> = [768i16, -768i16].iter().flat_map(|s| s.to_le_bytes()).collect();
        let wave_lossy = ServerAudioOutputPdu::Wave2(Wave2Pdu {
            timestamp: 40,
            format_no: 0,
            block_no: 2,
            audio_timestamp: 2000,
            data: Cow::Borrowed(&raw2),
        });
        let lossy_replies = lossy.process(2, &encode_vec(&wave_lossy).unwrap()).unwrap();
        assert!(lossy_replies.is_empty(), "lossy DVC does not confirm Wave2");

        let rec = cb.0.lock().unwrap();
        assert_eq!(rec.volumes.len(), 1);
        assert_eq!(
            rec.pcm_chunks,
            vec![(raw1, 48_000, 2), (raw2, 48_000, 2)]
        );
    }

    #[test]
    fn static_rdpsnd_survives_volume_before_training_and_still_plays_wave2() {
        let cb = Arc::new(MockAudioCb(Mutex::new(RecordedAudio::default())));
        let mut rdpsnd = new_static_client(state_with_cb(Arc::clone(&cb)));

        let srv_fmt = ServerAudioOutputPdu::AudioFormat(ServerAudioFormatPdu {
            version: Version::V8,
            formats: vec![FALLBACK_FORMATS[0].clone()],
        });
        rdpsnd.process(&encode_vec(&srv_fmt).unwrap()).unwrap();

        // Volume arrives BEFORE Training — ironrdp-rdpsnd 0.11.0 transitioned to Stop here.
        let vol = ServerAudioOutputPdu::Volume(VolumePdu {
            volume_left: 0xFFFF,
            volume_right: 0xFFFF,
        });
        rdpsnd.process(&encode_vec(&vol).unwrap()).unwrap();

        let training = ServerAudioOutputPdu::Training(TrainingPdu {
            timestamp: 77,
            data: vec![0u8; 16],
        });
        let train_replies = rdpsnd.process(&encode_vec(&training).unwrap()).unwrap();
        let confirm = decode::<ClientAudioOutputPdu>(
            &train_replies[0].encode_unframed_pdu().unwrap(),
        )
        .unwrap();
        assert_eq!(
            confirm,
            ClientAudioOutputPdu::TrainingConfirm(TrainingConfirmPdu {
                timestamp: 77,
                pack_size: 24, // 8-byte header + 16-byte data
            })
        );

        let raw: Vec<u8> = [1200i16, -1200i16].iter().flat_map(|s| s.to_le_bytes()).collect();
        let wave2 = ServerAudioOutputPdu::Wave2(Wave2Pdu {
            timestamp: 90,
            format_no: 0,
            block_no: 3,
            audio_timestamp: 4000,
            data: Cow::Borrowed(&raw),
        });
        let wave_replies = rdpsnd.process(&encode_vec(&wave2).unwrap()).unwrap();
        assert_eq!(wave_replies.len(), 1);

        let rec = cb.0.lock().unwrap();
        assert_eq!(rec.volumes.len(), 1);
        assert_eq!(rec.pcm_chunks, vec![(raw, 48_000, 2)]);
    }

    #[test]
    fn pre_v8_split_wave_info_and_bare_wave_payload_delivers_pcm() {
        let cb = Arc::new(MockAudioCb(Mutex::new(RecordedAudio::default())));
        let mut rdpsnd = new_static_client(state_with_cb(Arc::clone(&cb)));

        let srv_fmt = ServerAudioOutputPdu::AudioFormat(ServerAudioFormatPdu {
            version: Version::V6,
            formats: vec![FALLBACK_FORMATS[0].clone()],
        });
        rdpsnd.process(&encode_vec(&srv_fmt).unwrap()).unwrap();

        let raw: Vec<u8> = [100i16, -100i16, 200i16, -200i16]
            .iter()
            .flat_map(|s| s.to_le_bytes())
            .collect();
        let wave_info = ServerAudioOutputPdu::Wave(pdu::WavePdu {
            timestamp: 150,
            format_no: 0,
            block_no: 5,
            data_prefix: raw[..4].try_into().unwrap(),
            audio_length: raw.len() as u16,
        });
        let info_replies = rdpsnd.process(&encode_vec(&wave_info).unwrap()).unwrap();
        assert!(info_replies.is_empty());

        let wave_data = pdu::WaveDataPdu {
            data: raw[4..].to_vec(),
        };
        let data_replies = rdpsnd.process(&encode_vec(&wave_data).unwrap()).unwrap();
        assert_eq!(data_replies.len(), 1);

        let rec = cb.0.lock().unwrap();
        assert_eq!(rec.pcm_chunks, vec![(raw, 48_000, 2)]);
    }

    #[test]
    fn patch_client_info_sets_remote_console_audio_and_clears_no_audio_playback() {
        use ironrdp_pdu::rdp::client_info::{
            AddressFamily, ClientInfo, CompressionType, Credentials, ExtendedClientInfo,
            ExtendedClientOptionalInfo,
        };

        let pdu = ClientInfoPdu {
            security_header: BasicSecurityHeader {
                flags: BasicSecurityHeaderFlags::INFO_PKT,
            },
            client_info: ClientInfo {
                credentials: Credentials {
                    username: "alice".to_owned(),
                    password: "secret".to_owned(),
                    domain: None,
                },
                code_page: 0,
                flags: ClientInfoFlags::MOUSE | ClientInfoFlags::NO_AUDIO_PLAYBACK,
                compression_type: CompressionType::K8,
                alternate_shell: String::new(),
                work_dir: String::new(),
                extra_info: ExtendedClientInfo {
                    address_family: AddressFamily::INET,
                    address: "10.0.0.2".to_owned(),
                    dir: String::new(),
                    optional_data: ExtendedClientOptionalInfo::default(),
                },
                password_cookie: None,
            },
        };
        let raw_sdr = mcs::SendDataRequest {
            initiator_id: 1007,
            channel_id: 1003,
            user_data: Cow::Owned(encode_vec(&pdu).unwrap()),
        };
        let wire = encode_vec(&X224(raw_sdr)).unwrap();

        // Non-ClientInfo frames return None untouched.
        assert!(patch_client_info_remote_console_audio(&[0x03, 0x00, 0x00, 0x08, 0x02, 0xF0, 0x80, 0x00]).is_none());

        let patched = patch_client_info_remote_console_audio(&wire).expect("patched ClientInfoPdu");
        let X224(decoded_sdr) = decode::<X224<mcs::SendDataRequest<'_>>>(&patched).unwrap();
        assert_eq!(decoded_sdr.initiator_id, 1007);
        assert_eq!(decoded_sdr.channel_id, 1003);
        let decoded_info = decode::<ClientInfoPdu>(decoded_sdr.user_data.as_ref()).unwrap();
        assert!(decoded_info
            .client_info
            .flags
            .contains(ClientInfoFlags::REMOTE_CONSOLE_AUDIO));
        assert!(!decoded_info
            .client_info
            .flags
            .contains(ClientInfoFlags::NO_AUDIO_PLAYBACK));
        assert_eq!(decoded_info.client_info.credentials.username, "alice");
    }

    #[test]
    fn dvc_factory_reopens_audio_playback_channel_after_server_close() {
        use ironrdp_dvc::pdu::{
            ClosePdu, CreateRequestPdu, CreationStatus, DrdynvcClientPdu, DrdynvcServerPdu,
        };
        use ironrdp_dvc::DrdynvcClient;

        let cb = Arc::new(MockAudioCb(Mutex::new(RecordedAudio::default())));
        let mut drdynvc = attach_to_drdynvc(DrdynvcClient::new(), state_with_cb(Arc::clone(&cb)));

        for channel_id in [3u32, 4u32] {
            let create = DrdynvcServerPdu::Create(CreateRequestPdu::new(
                channel_id,
                DVC_CHANNEL_NAME.to_owned(),
            ));
            let replies = drdynvc.process(&encode_vec(&create).unwrap()).unwrap();
            let create_resp = replies
                .iter()
                .map(|msg| decode::<DrdynvcClientPdu>(&msg.encode_unframed_pdu().unwrap()).unwrap())
                .find_map(|pdu| match pdu {
                    DrdynvcClientPdu::Create(resp) => Some(resp),
                    _ => None,
                })
                .expect("CreateResponsePdu");
            assert_eq!(create_resp.channel_id(), channel_id);
            assert_eq!(create_resp.creation_status(), CreationStatus::OK);

            let close = DrdynvcServerPdu::Close(ClosePdu::new(channel_id));
            let close_replies = drdynvc.process(&encode_vec(&close).unwrap()).unwrap();
            assert_eq!(close_replies.len(), 1);
        }
    }
}
