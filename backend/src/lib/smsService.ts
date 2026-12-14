import { env } from '../config/env.js';
import type { AlertCategory, EmergencyIncident } from './emailService.js';

const IPROG_SMS_API_URL = 'https://sms.iprogtech.com/api/v1/sms_messages';

/** Cooldown per recipient: 5 seconds */
const COOLDOWN_MS = 5 * 1000;
const lastSentAt = new Map<string, number>();

function batchKind(incidents: EmergencyIncident[]): AlertCategory | 'mixed' {
    const hasDrowsiness = incidents.some((incident) => incident.category === 'drowsiness');
    const hasAlert = incidents.some((incident) => incident.category !== 'drowsiness');
    if (hasDrowsiness && hasAlert) return 'mixed';
    return hasDrowsiness ? 'drowsiness' : 'alert';
}

function severityLabel(confidence: number): string {
    if (confidence >= 0.8) return 'High';
    if (confidence >= 0.5) return 'Medium';
    return 'Low';
}

/**
 * Normalizes Philippine mobile numbers into 639XXXXXXXXX format required by iProg SMS API.
 */
function normalizePhilippineNumber(raw: string): string {
    const cleaned = raw.replace(/[\s()-]/g, '').trim();
    if (cleaned.startsWith('+639') && cleaned.length === 13) {
        return cleaned.slice(1); // +639XXXXXXXXX -> 639XXXXXXXXX
    }
    if (cleaned.startsWith('09') && cleaned.length === 11) {
        return '63' + cleaned.slice(1); // 09XXXXXXXXX -> 639XXXXXXXXX
    }
    return cleaned;
}

export function isEmergencySmsConfigured(): boolean {
    return Boolean(
        process.env.IPROG_API_TOKEN ||
        (env as Record<string, unknown>).iprogApiToken
    );
}

/**
 * Formats a concise emergency SMS alert for iProg delivery.
 */
export function buildEmergencySmsText(
    driverName: string | null,
    incidents: EmergencyIncident[]
): string {
    const rawName = driverName?.trim() || 'A D.R.I.V.E. driver';
    const name = rawName.charAt(0).toUpperCase() + rawName.slice(1);
    const kind = batchKind(incidents);
    const kindWord = kind === 'drowsiness' ? 'Drowsiness' : kind === 'alert' ? 'System' : 'Safety';

    const latest = incidents[incidents.length - 1];
    const when = [latest?.date, latest?.time]
        .map((v) => (v ?? '').trim())
        .filter(Boolean)
        .join(' ');
    const trip = (latest?.tripLabel ?? '').trim();
    const severity = severityLabel(latest?.confidence ?? 0);

    const details = [
        `D.R.I.V.E. ${kindWord} Alert: ${name} triggered ${incidents.length} safety alert(s) (Severity: ${severity}).`,
        when ? `Time: ${when}.` : '',
        trip ? `Trip: ${trip}.` : '',
        'Please contact the driver to confirm they are safe or advise them to pull over and rest. Hotlines: 911 | Red Cross 143 | PNP 117.',
    ].filter(Boolean);

    return details.join(' ');
}

export async function sendEmergencyIncidentSms(
    recipients: string[],
    driverName: string | null,
    incidents: EmergencyIncident[]
): Promise<boolean> {
    const apiToken = (
        process.env.IPROG_API_TOKEN ||
        String((env as Record<string, unknown>).iprogApiToken || '')
    ).trim();

    if (!apiToken || incidents.length === 0) return false;

    const validNumbers = [...new Set(
        recipients
            .map((num) => normalizePhilippineNumber(String(num || '')))
            .filter((num) => /^639\d{9}$/.test(num))
    )];

    if (validNumbers.length === 0) return false;

    const readyNumbers = validNumbers.filter((num) => {
        const last = lastSentAt.get(num) ?? 0;
        return Date.now() - last >= COOLDOWN_MS;
    });

    if (readyNumbers.length === 0) {
        console.log('[emergencySms] Cooldown active for all recipients; skipping duplicate SMS.');
        return false;
    }

    const now = Date.now();
    for (const num of readyNumbers) {
        lastSentAt.set(num, now);
    }

    const message = buildEmergencySmsText(driverName, incidents);
    let anySucceeded = false;

    for (const phoneNumber of readyNumbers) {
        try {
            const res = await fetch(IPROG_SMS_API_URL, {
                method: 'POST',
                headers: {
                    'Content-Type': 'application/json',
                    'Accept': 'application/json',
                },
                body: JSON.stringify({
                    api_token: apiToken,
                    phone_number: phoneNumber,
                    message,
                }),
            });

            const responseText = await res.text();
            let parsedStatus: number | undefined;
            try {
                const parsed = JSON.parse(responseText) as { status?: number };
                parsedStatus = parsed.status;
            } catch {
                // Non-JSON response fallback
            }

            if (!res.ok || (parsedStatus !== undefined && parsedStatus !== 200)) {
                console.error(`[emergencySms] iProg HTTP/API error for ${phoneNumber}:`, res.status, responseText);
                lastSentAt.delete(phoneNumber);
                continue;
            }

            anySucceeded = true;
            console.log(`[emergencySms] Sent ${incidents.length} alert incident(s) to ${phoneNumber}: ${responseText}`);
        } catch (error) {
            console.error(`[emergencySms] iProg request failed for ${phoneNumber}:`, error);
            lastSentAt.delete(phoneNumber);
        }
    }

    return anySucceeded;
}