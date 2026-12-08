import { env } from '../config/env.js';
import type { AlertCategory, EmergencyIncident } from './emailService.js';

const SEMAPHORE_API_URL = 'https://api.semaphore.co/api/v4/messages';

/** At most one alert SMS per recipient in this window, matching emailService.ts */
const COOLDOWN_MS = 5 * 60 * 1000;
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
 * Formats a concise emergency SMS alert for Semaphore delivery.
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
    const apiKey =
        process.env.SEMAPHORE_API_KEY ||
        String((env as Record<string, unknown>).semaphoreApiKey || '');
    const senderName = (
        process.env.SEMAPHORE_SENDER_NAME ||
        String((env as Record<string, unknown>).semaphoreSenderName || '')
    ).trim();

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

        console.log(`[emergencySms] Sent ${incidents.length} alert incident(s) to ${readyNumbers.join(', ')}: ${responseText}`);
        return true;
    } catch (error) {
        console.error('[emergencySms] Semaphore request failed:', error);
        for (const num of readyNumbers) lastSentAt.delete(num);
        return false;
    }
}