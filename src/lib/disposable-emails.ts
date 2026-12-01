// Well-known disposable / throwaway email domains. Registrations from these
// exist purely to farm the welcome credits — block them at sign-up.
// This is a pragmatic list of the most-abused providers; extend freely.

const DISPOSABLE_DOMAINS = new Set([
  '10minutemail.com',
  '20minutemail.com',
  '33mail.com',
  'anonbox.net',
  'burnermail.io',
  'dispostable.com',
  'emailondeck.com',
  'fakeinbox.com',
  'getairmail.com',
  'getnada.com',
  'grr.la',
  'guerrillamail.com',
  'guerrillamail.net',
  'guerrillamail.org',
  'guerrillamailblock.com',
  'harakirimail.com',
  'inbox-bear.com',
  'mail-temporaire.fr',
  'mail7.io',
  'mailcatch.com',
  'maildrop.cc',
  'mailinator.com',
  'mailnesia.com',
  'mailsac.com',
  'moakt.com',
  'mohmal.com',
  'mytemp.email',
  'nowmymail.com',
  'sharklasers.com',
  'spam4.me',
  'spambog.com',
  'spamgourmet.com',
  'temp-inbox.com',
  'temp-mail.io',
  'temp-mail.org',
  'tempail.com',
  'tempinbox.com',
  'tempm.com',
  'tempmail.net',
  'tempmail.plus',
  'tempmailo.com',
  'tempr.email',
  'throwawaymail.com',
  'trashmail.com',
  'trashmail.de',
  'trbvm.com',
  'vomoto.com',
  'wegwerfmail.de',
  'yopmail.com',
  'yopmail.fr',
  'yopmail.net',
])

// Also catch the many domain aliases of the same throwaway networks.
const DISPOSABLE_PATTERNS = [
  /(^|\.)guerrillamail\./,
  /(^|\.)yopmail\./,
  /(^|\.)tempmail/,
  /(^|\.)trashmail\./,
  /(^|\.)spam\d?\./,
  /(^|\.)throwaway/,
]

/**
 * True when the email domain is a known disposable / throwaway provider.
 * Expects an already-normalized (lowercase) email address.
 */
export function isDisposableEmail(email: string): boolean {
  const domain = email.split('@')[1]?.toLowerCase() ?? ''
  if (!domain) return false
  if (DISPOSABLE_DOMAINS.has(domain)) return true
  return DISPOSABLE_PATTERNS.some((re) => re.test(domain))
}
