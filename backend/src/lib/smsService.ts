import { env } from '../config/env.js';
import type { AlertCategory, EmergencyIncident } from './emailService.js';

const SEMAPHORE_API_URL = 'https://api.semaphore.co/api/v4/messages';

/** At most one alert SMS per recipient in this window, matching emailService.ts */
const COOLDOWN_MS = 5 * 60 * 1000;
const lastSentAt = new Map<string, number>();

const HOTLINES = [
    { label: 'National Emergency', number: '911' },
    { label: 'Red Cross', number: '143' },
    { label: 'PNP', number: '117' },
    { label: 'MMDA', number: '136' },
];

const SAFETY_NOTE =
    'Automated safety notification. If the driver confirms they are safe, no further action is needed. ' +
    'Otherwise, please advise them to pull over and rest before continuing their trip.';

function categoryLabel(category: AlertCategory | undefined): string {
    return category === 'drowsiness' ? 'Drowsiness Alert' : 'System Alert';
}

function batchKind(incidents: EmergencyIncident[]): AlertCategory | 'mixed' {
    const hasDrowsiness = incidents.some((incident) => incident.category === 'drowsiness');
    const hasAlert = incidents.some((incident) => incident.category !== 'drowsiness');
    if (hasDrowsiness && hasAlert) return 'mixed';
    return hasDrowsiness ? 'drowsiness' : 'alert';
}

function describeIncident(incident: EmergencyIncident): { headline: string; guidance: string } {
    const type = (incident.incidentType ?? '').trim().toLowerCase();

    if (type === 'drowsiness' || incident.category === 'drowsiness') {
        return {
            headline: 'Possible Driver Drowsiness or Fatigue',
            guidance:
                'The driver showed signs of prolonged stillness or reduced alertness while on the road. Please check in on them to make sure they are awake and able to take a safe rest stop.',
        };
    }

    if (type === 'motion') {
        return {
            headline: 'Abrupt or Unusual Activity During Drive',
            guidance:
                'A sudden or sharp shift was recorded during the trip, which may happen during hard braking, swerving, or bumpy road conditions. Please reach out to confirm the driver is safe.',
        };
    }

    return {
        headline: 'Unusual Driving Activity Flagged',
        guidance:
            'The safety monitor noticed an irregular event during the trip that may require attention. Please contact the driver when safe to verify their condition.',
    };
}

function severityLabel(confidence: number): string {
    if (confidence >= 0.8) return 'High';
    if (confidence >= 0.5) return 'Medium';
    return 'Low';
}

function normalizePhilippineNumber(raw: string): string {
    const cleaned = raw.replace(/[\s()-]/g, '').trim();
    if (cleaned.startsWith('+639') && cleaned.length === 13) {
        return '0' + cleaned.slice(3);
    }
    return cleaned;
}

export function isEmergencySmsConfigured(): boolean {
    return Boolean(process.env.SEMAPHORE_API_KEY || (env as Record<string, unknown>).semaphoreApiKey);
}

/**
 * Formats the exact same alert structure as emailService.ts for SMS delivery.
 */
export function buildEmergencySmsText(
    driverName: string | null,
    incidents: EmergencyIncident[]
): string {
    const rawName = driverName?.trim() || 'A D.R.I.V.E. driver';
    const name = rawName.charAt(0).toUpperCase() + rawName.slice(1);
    const kind = batchKind(incidents);
    const kindWord = kind === 'drowsiness' ? 'Drowsiness' : kind === 'alert' ? 'System' : 'Safety';

    const heading =
        kind === 'drowsiness'
            ? 'Drowsiness alert while driving'
            : kind === 'alert'
              ? 'System alert while driving'
              : 'Safety alerts while driving';

    const incidentBlocks = incidents.map((incident) => {
        const when = [incident.date, incident.time]
            .map((value) => (value ?? '').trim())
            .filter((value) => value.length > 0)
            .join(' at ');
        const trip = (incident.tripLabel ?? '').trim();
        const info = describeIncident(incident);
        const lines = [
            `[${categoryLabel(incident.category)}] ${info.headline} (Severity: ${severityLabel(incident.confidence)})`,
            info.guidance,
        ];
        if (when) lines.push(`Detected: ${when}`);
        if (trip) lines.push(`Trip: ${trip}`);
        return lines.join('\n');
    });

    const hotlinesLine =
        'EMERGENCY HOTLINES (PH): ' + HOTLINES.map((h) => `${h.label}: ${h.number}`).join(' | ');

    return [
        `D.R.I.V.E. ${kindWord} Alert`,
        `${heading}. ${name} triggered a safety check while on the road. Review the details below and reach out to confirm they are safe.`,
        '',
        ...incidentBlocks,
        '',
        hotlinesLine,
        '',
        SAFETY_NOTE,
        '- D.R.I.V.E. Safety Team',
    ].join('\n');
}

export async function sendEmergencyIncidentSms(
    recipients: string[],
    driverName: string | null,
    incidents: EmergencyIncident[]
): Promise<boolean> {
    const apiKey =
        process.env.SEMAPHORE_API_KEY ||
        String((env as Record<string, unknown>).semaphoreApiKey || '');
    const senderName =
        process.env.SEMAPHORE_SENDER_NAME ||
        String((env as Record<string, unknown>).semaphoreSenderName || 'DRIVEAlert');

    if (!apiKey || incidents.length === 0) return false;

    const validNumbers = [...new Set(
        recipients
            .map((num) => normalizePhilippineNumber(String(num || '')))
            .filter((num) => /^(09\d{9}|639\d{9})$/.test(num))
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

    try {
        const params = new URLSearchParams();
        params.append('apikey', apiKey);
        params.append('number', readyNumbers.join(','));
        params.append('message', message);
        if (senderName) {
            params.append('sendername', senderName);
        }

        const res = await fetch(SEMAPHORE_API_URL, {
            method: 'POST',
            headers: {
                'Content-Type': 'application/x-www-form-urlencoded',
            },
            body: params.toString(),
        });

        const responseText = await res.text();
        if (!res.ok) {
            console.error('[emergencySms] Semaphore HTTP error:', res.status, responseText);
            for (const num of readyNumbers) lastSentAt.delete(num);
            return false;
        }

        console.log(`[emergencySms] Sent ${incidents.length} alert incident(s) to ${readyNumbers.join(', ')}`);
        return true;
    } catch (error) {
        console.error('[emergencySms] Semaphore request failed:', error);
        for (const num of readyNumbers) lastSentAt.delete(num);
        return false;
    }
}