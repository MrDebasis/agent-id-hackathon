/**
 * The live audio, through Agora's browser SDK: joins the session's channel, sends the microphone and plays the
 * agent's voice (Murf, spoken by the Agora agent). Nothing else in the app knows about Agora.
 *
 * The SDK is loaded only when a conversation starts, so the rest of the app never pays for it.
 *
 * @param info     { appId, channel, uid, token, agentUid } from POST /api/service-agent/sessions/{key}/voice
 * @param handlers onAgent(present)   the agent's voice arrived in the channel, or left it
 *                 onLevels({ agent, you })   how loud each side is right now, 0 to 1
 *                 onDropped()        the connection was lost for good
 * @returns { setMuted(muted), leave() }
 */
export async function joinVoice(info, { onAgent, onLevels, onDropped } = {}) {
  const { default: AgoraRTC } = await import('agora-rtc-sdk-ng');
  AgoraRTC.setLogLevel(3);                                   // warnings and errors only
  const client = AgoraRTC.createClient({ mode: 'rtc', codec: 'vp8' });

  client.on('user-published', async (user, mediaType) => {
    if (mediaType !== 'audio') return;
    await client.subscribe(user, 'audio');
    user.audioTrack?.play();
    onAgent?.(true);
  });
  client.on('user-left', (user) => {
    if (String(user.uid) === String(info.agentUid)) onAgent?.(false);
  });
  client.on('connection-state-change', (now, before, reason) => {
    if (now === 'DISCONNECTED' && reason !== 'LEAVE') onDropped?.();
  });
  client.enableAudioVolumeIndicator();
  client.on('volume-indicator', (volumes) => {
    const level = (uid) => Math.min(1, (volumes.find((v) => String(v.uid) === String(uid))?.level || 0) / 60);
    onLevels?.({ agent: level(info.agentUid), you: level(info.uid) });
  });

  await client.join(info.appId, info.channel, info.token, info.uid);
  let mic;
  try {
    mic = await AgoraRTC.createMicrophoneAudioTrack({ AEC: true, ANS: true, AGC: true });
    await client.publish([mic]);
  } catch (e) {
    await client.leave().catch(() => {});
    const denied = new Error('microphone');
    denied.microphone = true;
    throw denied;
  }

  return {
    setMuted: (muted) => mic.setMuted(muted),
    leave: async () => {
      mic.close();
      await client.leave().catch(() => {});
    },
  };
}

/**
 * Asks for the microphone before anything is started, so no agent is left waiting on a permission prompt.
 * Throws an error marked `microphone` when the browser or the person says no.
 */
export async function askMicrophone() {
  try {
    const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
    stream.getTracks().forEach((track) => track.stop());
  } catch {
    const denied = new Error('microphone');
    denied.microphone = true;
    throw denied;
  }
}
