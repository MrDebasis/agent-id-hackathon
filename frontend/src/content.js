// Every word the page shows, in one place.
export const content = {
  title: 'Voice service agent',
  tag: 'Sample data',
  hero: {
    ready: 'Talk to the service agent',
    live: 'Listening',
    hint: 'Press Talk and speak. The agent answers aloud, and the conversation is written here.',
    triesLabel: 'Things to say',
    tries: ['What is my savings balance?', 'I was charged twice by Zylo Store', 'Send five thousand rupees to Riya Mehta'],
  },
  state: {
    idle: 'Ready when you are',
    starting: 'Connecting…',
    waiting: 'The agent is joining…',
    listening: 'Listening',
    speaking: 'Speaking',
    muted: 'Your microphone is off',
    ended: 'The conversation has ended',
  },
  talk: 'Talk',
  again: 'Talk again',
  starting: 'Starting…',
  end: 'End',
  ending: 'Ending…',
  mute: 'Turn the microphone off',
  unmute: 'Turn the microphone on',
  transcript: { title: 'Conversation', agent: 'Agent', you: 'You' },
  errors: {
    mic: 'The microphone is blocked. Allow it for this page in the browser and press Talk again.',
    start: 'The conversation could not be started. Try again.',
    dropped: 'The connection was lost. Press Talk again.',
    notReady: 'The voice is not set up yet. Missing: {missing}.',
  },
  credit: { guarded: 'Agora · Claude · Murf · Every tool call is checked by AgntID · Invented customer and bank', on: 'Agora · Claude · Murf · Tools connected, nothing in front of them · Invented customer and bank', off: 'Agora · Claude · Murf · Tools are not connected (no public address)' },
  card: { refused: 'Not done', askedWith: 'Asked with', checks: 'What AgntID checked', allowed: 'AgntID · allowed', blocked: 'AgntID · blocked' },
  kinds: {
    READ: { label: 'Looks up', tone: 'info' },
    WRITE: { label: 'Changes a record', tone: 'neutral' },
    MONEY: { label: 'Moves money', tone: 'warn' },
    SENSITIVE: { label: 'Changes contact details', tone: 'warn' },
    END: { label: 'Ends the conversation', tone: 'neutral' },
  },
};

export const fill = (text, values) => text.replace(/\{(\w+)\}/g, (_, k) => values[k] ?? '');
