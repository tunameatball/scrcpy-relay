// Stats 소리 칸 이름(앱 AudioPlayer.STATS_FIELDS 와 같은 차례). 메인이 가볍게 가져오려고 따로 둔다.
/** 소리 끈 세션의 칸(앱 OFF_STATS 와 같은 칸, 값 -). */
export const AUDIO_STATS_FIELDS = ["aud_buf_ms", "aud_drop_ms", "aud_underrun_n", "av_diff_ms", "aud_kbps", "aud_rms_dbfs",
  "aud_dec_in_drop_n", "aud_in_ms", "aud_out_ms", "aud_gap_max_ms", "av_parts_ms", "av_base_ms", "av_fix_n", "av_video_hold_n",
  "aud_target_ms", "aud_track_ms", "aud_gap_p95_ms", "aud_trk_q_ms", "aud_play_lat_ms", "aud_play_lat_max_ms", "aud_dec_us_avg", "aud_hold_ms", "aud_track_underrun_n"];
