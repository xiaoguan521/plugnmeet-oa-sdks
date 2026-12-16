import { url as urlKit, util } from '@kit.ArkTS';

interface JwtPayloadSubset {
  room_id?: string;
  user_id?: string;
  sub?: string;
}

/**
 * Pure ArkTS origin allowlist guard and JWT session key builder.
 */
export class PlugNmeetOriginGuard {

  static normalizeOrigin(rawUrl: string): string {
    const trimmed = rawUrl.trim();
    if (trimmed.length === 0) {
      return '';
    }
    if (trimmed === '*') {
      return '*';
    }
    try {
      const parsed = urlKit.URL.parseURL(trimmed);
      const protocol = parsed.protocol.toLowerCase();
      if (protocol !== 'http:' && protocol !== 'https:') {
        return '';
      }
      const hostname = parsed.hostname.toLowerCase();
      if (hostname.length === 0) {
        return '';
      }
      const port = parsed.port;
      const isDefault = (protocol === 'http:' && port === '80') || (protocol === 'https:' && port === '443');
      if (port.length > 0 && !isDefault) {
        return `${protocol}//${hostname}:${port}`;
      }
      return `${protocol}//${hostname}`;
    } catch {
      return '';
    }
  }

  static isOriginAllowed(requestingUrl: string, allowedOrigins: Set<string>): boolean {
    if (allowedOrigins.size === 0) {
      return false;
    }
    if (allowedOrigins.has('*')) {
      return true;
    }
    const origin = PlugNmeetOriginGuard.normalizeOrigin(requestingUrl);
    return origin.length > 0 && allowedOrigins.has(origin);
  }

  static buildSessionKey(rawUrl: string): string {
    const trimmed = rawUrl.trim();
    const origin = PlugNmeetOriginGuard.normalizeOrigin(trimmed);
    if (origin.length === 0) {
      return '';
    }
    try {
      const parsed = urlKit.URL.parseURL(trimmed);
      const pathname = parsed.pathname.length > 0 ? parsed.pathname : '/';
      const token = parsed.params.get('access_token');
      if (token && token.length > 0) {
        const claims = PlugNmeetOriginGuard.decodeJwtPayload(token);
        const roomId = claims?.room_id ? claims.room_id.trim() : '';
        const userId = (claims?.user_id ? claims.user_id.trim() : '') || (claims?.sub ? claims.sub.trim() : '');
        if (roomId.length > 0 && userId.length > 0) {
          return `${origin}${pathname}#room=${roomId}&user=${userId}`;
        }
        return `${origin}${pathname}?access_token=${token}`;
      }
      const search = parsed.search;
      return `${origin}${pathname}${search}`;
    } catch {
      return '';
    }
  }

  private static decodeJwtPayload(token: string): JwtPayloadSubset | null {
    const parts = token.split('.');
    if (parts.length !== 3 || parts[1].length === 0) {
      return null;
    }
    try {
      let base64 = parts[1].replace(/-/g, '+').replace(/_/g, '/');
      const rem = base64.length % 4;
      if (rem !== 0) {
        base64 += '='.repeat(4 - rem);
      }
      const helper = new util.Base64Helper();
      const bytes = helper.decodeSync(base64);
      const decoder = util.TextDecoder.create('utf-8');
      const jsonText = decoder.decodeToString(bytes);
      return JSON.parse(jsonText) as JwtPayloadSubset;
    } catch {
      return null;
    }
  }
}
