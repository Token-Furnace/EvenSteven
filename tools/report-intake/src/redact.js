/**
 * Second pass over the text. The app's ReportSanitizer already ran and is the
 * strict one; the user saw its result. This one catches what an altered or older
 * app lets through, and has to leave stack lines and dates alone.
 */
// First, because they reach past the commas and semicolons that end a word below.
const ADDRESSES = [
  /(?<![\w])(?:sips?|tel|smsto|sms|mmsto|mms|im|xmpp|mailto):[^\s]+/giu,
  /(?<![\w])(?:[a-z][a-z0-9+.-]{1,20}:\/\/|www\.)[^\s]+/giu,
];

const PATTERNS = [
  /(?<![\w.])(?:\d{1,3}\.){3}\d{1,3}(?![\w.])/gu,
  /(?<![\w:])(?:[0-9a-f]{1,4}:){4,7}[0-9a-f]{1,4}(?![\w:])/giu,
  /(?<![\w:])(?:[0-9a-f]{1,4}:){1,7}:(?:[0-9a-f]{1,4}(?::[0-9a-f]{1,4}){0,6})?(?![\w:])/giu,
  /(?<![\w])(?:password|passwd|pwd|passcode|token|secret)["']?\s*[:=]\s*[^\s]+/giu,
  // +country numbers, North American groups, and any plain run of seven digits.
  /\+\p{Nd}(?:[\s().-]{0,3}\p{Nd}){6,14}/gu,
  /(?<!\p{Nd})\(?\p{Nd}{3}\)?[\s.-]{0,2}\p{Nd}{3}[\s.-]?\p{Nd}{4}(?!\p{Nd})/gu,
  /\p{Nd}{7,}/gu,
];

// Word by word, because one pattern for user@host is slow on long text without spaces.
const removeUserAtHost = (text) =>
  text.replace(/[^\s<>"'(),;]+/gu, (word) => (/^@*[^@]+@+[^@]/u.test(word) ? '[removed]' : word));

const removeAll = (patterns, text) => patterns.reduce((t, pattern) => t.replace(pattern, '[removed]'), text);

export const redact = (text) => removeAll(PATTERNS, removeUserAtHost(removeAll(ADDRESSES, text)));
