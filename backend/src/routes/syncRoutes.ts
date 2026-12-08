import { Router, Response } from 'express';
import { supabase } from '../lib/supabase.js';
import { requireAuth, AuthenticatedRequest } from '../middleware/requireAuth.js';
import {
    AlertCategory,
    EmergencyIncident,
    isEmergencyEmailConfigured,
    sendEmergencyIncidentEmail,
} from '../lib/emailService.js';
import {
    isEmergencySmsConfigured,
    sendEmergencyIncidentSms,
} from '../lib/smsService.js';

const router: Router = Router();

const MAX_TRIPS = 100;
const MAX_INCIDENTS = 300;
const MAX_DELETES = 100;
const MAX_DESCRIPTION = 160;
const MAX_SHORT_TEXT = 64;
const MAX_LABEL = 120;
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
// Labels the on-device monitor emits for a drowsiness event. Anything else it
// records (e.g. "Motion") is treated as a system alert.
const DROWSINESS_TYPES = ['microsleep', 'drowsiness', 'sleep', 'fatigue', 'drowsy', 'eye', 'yawn'];

type TripRow = {
    id: string;
    user_id: string;
    start_time: string;
    end_time: string | null;
    status: string;
    origin: string;
    destination: string;
    created_at: string;
};

type IncidentRow = {
    id: string;
    trip_id: string;
    user_id: string;
    description: string;
    time: string;
    incident_type: string;
    confidence: number;
    device_timestamp: number;
    is_synced: boolean;
    created_at: string;
};

function clampText(value: unknown, max: number): string {
    return String(value ?? '').trim().slice(0, max);
}

function readTimestamp(value: unknown): string | null {
    const raw = typeof value === 'string' ? value.trim() : '';
    if (!raw) return null;
    const parsed = new Date(raw);
    return Number.isNaN(parsed.getTime()) ? null : parsed.toISOString();
}

function readTrip(raw: unknown): Omit<TripRow, 'user_id'> | null {
    const row = (raw ?? {}) as Record<string, unknown>;
    const id = String(row.id ?? '');
    if (!UUID_PATTERN.test(id)) return null;

    const startTime = readTimestamp(row.start_time);
    if (!startTime) return null;

    return {
        id,
        start_time: startTime,
        end_time: readTimestamp(row.end_time),
        status: clampText(row.status, 32) || 'COMPLETED',
        origin: clampText(row.origin, MAX_LABEL) || 'Current location',
        destination: clampText(row.destination, MAX_LABEL) || 'Destination',
        created_at: readTimestamp(row.created_at) ?? startTime,
    };
}

function readIncident(raw: unknown): Omit<IncidentRow, 'user_id'> | null {
    const row = (raw ?? {}) as Record<string, unknown>;
    const id = String(row.id ?? '');
    const tripId = String(row.trip_id ?? '');
    if (!UUID_PATTERN.test(id) || !UUID_PATTERN.test(tripId)) return null;

    const confidenceRaw = Number(row.confidence);
    const confidence = Number.isFinite(confidenceRaw)
        ? Math.min(Math.max(confidenceRaw, 0), 1)
        : 0;

    const timestampRaw = Number(row.device_timestamp);
    const deviceTimestamp = Number.isSafeInteger(timestampRaw) && timestampRaw > 0
        ? timestampRaw
        : Date.now();

    return {
        id,
        trip_id: tripId,
        description: clampText(row.description, MAX_DESCRIPTION) || 'Detection',
        time: clampText(row.time, 40),
        incident_type: clampText(row.incident_type, MAX_SHORT_TEXT) || 'Detection',
        confidence,
        device_timestamp: deviceTimestamp,
        is_synced: true,
        created_at: readTimestamp(row.created_at) ?? new Date(deviceTimestamp).toISOString(),
    };
}

/** Drowsiness detections and system alerts both notify the account owner. */
function classifyIncident(incidentType: string): AlertCategory {
    const normalized = incidentType.toLowerCase();
    return DROWSINESS_TYPES.some((type) => normalized.includes(type)) ? 'drowsiness' : 'alert';
}

router.post('/sync', requireAuth, async (req: AuthenticatedRequest, res: Response) => {
    try {
        // Ownership always comes from the token, never from the payload.
        const userId = String(req.auth?.userId ?? '').trim();
        if (!userId) {
            return res.status(401).json({ success: false, message: 'Authentication required.' });
        }

        const body = (req.body ?? {}) as Record<string, unknown>;
        const rawTrips = Array.isArray(body.trips) ? body.trips.slice(0, MAX_TRIPS) : [];
        const rawIncidents = Array.isArray(body.incidents) ? body.incidents.slice(0, MAX_INCIDENTS) : [];
        const rawDeletes = Array.isArray(body.deleteTripIds) ? body.deleteTripIds.slice(0, MAX_DELETES) : [];

        const deleteIds = rawDeletes
            .map((value) => String(value))
            .filter((id) => UUID_PATTERN.test(id));
        const deleteSet = new Set(deleteIds);

        if (deleteIds.length > 0) {
            const { error: incidentDeleteError } = await supabase
                .from('trip_incidents')
                .delete()
                .in('trip_id', deleteIds)
                .eq('user_id', userId);

            if (incidentDeleteError) {
                console.error('[sync] Incident delete error:', incidentDeleteError);
                return res.status(500).json({ success: false, message: 'Failed to delete the requested trips.' });
            }

            const { error: tripDeleteError } = await supabase
                .from('trips')
                .delete()
                .in('id', deleteIds)
                .eq('user_id', userId);

            if (tripDeleteError) {
                console.error('[sync] Trip delete error:', tripDeleteError);
                return res.status(500).json({ success: false, message: 'Failed to delete the requested trips.' });
            }
        }

        const tripRows: TripRow[] = rawTrips
            .map(readTrip)
            .filter((row): row is Omit<TripRow, 'user_id'> => row !== null && !deleteSet.has(row.id))
            .map((row) => ({ ...row, user_id: userId }));

        if (tripRows.length > 0) {
            const { error: tripError } = await supabase
                .from('trips')
                .upsert(tripRows, { onConflict: 'id' });

            if (tripError) {
                console.error('[sync] Trip upsert error:', tripError);
                return res.status(500).json({ success: false, message: 'Failed to sync offline trips.' });
            }
        }

        // Incidents can arrive after their trip was synced in an earlier batch,
        // so accept any trip this user owns, not just the ones in this payload.
        const candidateIncidents = rawIncidents
            .map(readIncident)
            .filter((row): row is Omit<IncidentRow, 'user_id'> => row !== null);

        const lookupTripIds = [...new Set([
            ...tripRows.map((row) => row.id),
            ...candidateIncidents.map((row) => row.trip_id),
        ])];

        const allowedTripIds = new Set<string>();
        if (lookupTripIds.length > 0) {
            const { data: ownedTrips, error: ownedError } = await supabase
                .from('trips')
                .select('id')
                .eq('user_id', userId)
                .in('id', lookupTripIds);

            if (ownedError) {
                console.error('[sync] Trip ownership lookup error:', ownedError);
                return res.status(500).json({ success: false, message: 'Failed to verify the offline trips.' });
            }

            (ownedTrips ?? []).forEach((row: { id: string }) => allowedTripIds.add(String(row.id)));
        }

        const incidentRows: IncidentRow[] = candidateIncidents
            .filter((row) => allowedTripIds.has(row.trip_id))
            .map((row) => ({ ...row, user_id: userId }));

        if (incidentRows.length > 0) {
            const { error: incidentError } = await supabase
                .from('trip_incidents')
                .upsert(incidentRows, { onConflict: 'id' });

            if (incidentError) {
                console.error('[sync] Incident upsert error:', incidentError);
                return res.status(500).json({ success: false, message: 'Failed to sync the offline incidents.' });
            }
        }

        // Email & SMS are best-effort side effects: an outage must never fail the
        // sync itself or interrupt the on-device detection/alert pipeline.
        let emailSentIds: string[] = [];
        try {
            emailSentIds = await dispatchEmergencyNotifications(userId);
        } catch (notifyErr: unknown) {
            console.error('[sync] Alert notification dispatch failed:', notifyErr);
        }

        return res.json({
            success: true,
            message: 'Offline data synced.',
            tripsSynced: tripRows.map((row) => row.id),
            incidentsSynced: incidentRows.map((row) => row.id),
            emailSentIds,
            deletedTripIds: deleteIds,
        });
    } catch (err: unknown) {
        console.error('[sync] Unexpected error:', err);
        return res.status(500).json({ success: false, message: 'Server error while syncing offline data.' });
    }
});

/**
 * Picks up every drowsiness detection and system alert that has not triggered
 * an alert notification yet, sending BOTH the Brevo email and the Semaphore SMS
 * with identical incident formatting and trip context.
 */
async function dispatchEmergencyNotifications(userId: string): Promise<string[]> {
    const emailConfigured = isEmergencyEmailConfigured();
    const smsConfigured = isEmergencySmsConfigured();

    if (!emailConfigured && !smsConfigured) {
        console.warn('[sync] Neither Brevo nor Semaphore is configured; alert notifications skipped.');
        return [];
    }

    const { data: pending, error } = await supabase
        .from('trip_incidents')
        .select('id,incident_type,confidence,description,time,trip_id,created_at')
        .eq('user_id', userId)
        .eq('email_sent', false)
        .order('device_timestamp', { ascending: true })
        .limit(100);

    if (error) {
        console.error('[sync] Pending notification lookup error:', error);
        return [];
    }

    const pendingIncidents = pending ?? [];
    if (pendingIncidents.length === 0) return [];

    const { data: userRow, error: userError } = await supabase
        .from('users')
        .select('email,full_name,phone_number,emergency_contact_phone')
        .eq('id', userId)
        .maybeSingle();

    if (userError) {
        console.error('[sync] Emergency recipient lookup error:', userError);
        return [];
    }

    // Trip context is optional: incidents raised outside a stored trip still send.
    const tripLabels = await loadTripLabels(pendingIncidents);

    const incidents: EmergencyIncident[] = pendingIncidents.map((row: Record<string, unknown>) => ({
        incidentType: String(row.incident_type ?? 'Detection'),
        confidence: Number(row.confidence ?? 0),
        description: String(row.description ?? ''),
        time: String(row.time ?? ''),
        date: formatDate(row.created_at),
        tripLabel: tripLabels.get(String(row.trip_id ?? '')),
        category: classifyIncident(String(row.incident_type ?? '')),
    }));

    const driverName = userRow?.full_name ?? null;

    // 1. Send Emergency Email (Brevo)
    let emailSent = false;
    const recipientEmail = String(userRow?.email ?? '').trim();
    if (emailConfigured && recipientEmail) {
        emailSent = await sendEmergencyIncidentEmail(recipientEmail, driverName, incidents);
    }

    // 2. Send Emergency SMS (Semaphore) to both Driver & Emergency Contact phones
    let smsSent = false;
    const smsRecipients = [
        String(userRow?.phone_number ?? '').trim(),
        String(userRow?.emergency_contact_phone ?? '').trim(),
    ].filter(Boolean);

    if (smsConfigured && smsRecipients.length > 0) {
        smsSent = await sendEmergencyIncidentSms(smsRecipients, driverName, incidents);
    }

    if (!emailSent && !smsSent) return [];

    const notifiedIds = pendingIncidents.map((row: Record<string, unknown>) => String(row.id));
    const { error: markError } = await supabase
        .from('trip_incidents')
        .update({ email_sent: true })
        .in('id', notifiedIds);

    if (markError) {
        console.error('[sync] Failed to mark incidents as notified:', markError);
        return [];
    }

    return notifiedIds;
}

/**
 * Resolves a short human-readable label for each incident's trip (route and
 * start date) so the alert email and SMS can show trip context when it exists.
 * Placeholder routes ("Current location → Destination") are left out.
 */
async function loadTripLabels(
    incidents: Record<string, unknown>[]
): Promise> {
    const labels = new Map<string, string>();
    const tripIds = [...new Set(
        incidents.map((row) => String(row.trip_id ?? '')).filter((id) => id.length > 0)
    )];
    if (tripIds.length === 0) return labels;

    const { data, error } = await supabase
        .from('trips')
        .select('id,origin,destination,start_time')
        .in('id', tripIds);

    if (error) {
        console.error('[sync] Trip lookup for alert notification failed:', error);
        return labels;
    }

    const isPlaceholder = (value: string) =>
        value === 'Current location' || value === 'Destination';

    (data ?? []).forEach((trip: Record<string, unknown>) => {
        const origin = String(trip.origin ?? '').trim();
        const destination = String(trip.destination ?? '').trim();
        const route = origin && destination && !(isPlaceholder(origin) && isPlaceholder(destination))
            ? `${origin} → ${destination}`
            : '';
        const started = formatDate(trip.start_time);
        const parts = [route, started ? `started ${started}` : ''].filter((part) => part.length > 0);
        if (parts.length > 0) labels.set(String(trip.id), parts.join(' · '));
    });

    return labels;
}

/** Formats a timestamp as e.g. "Nov 16, 2026" in Philippine time (Asia/Manila). */
function formatDate(value: unknown): string {
    const raw = typeof value === 'string' ? value.trim() : '';
    if (!raw) return '';
    const parsed = new Date(raw);
    if (Number.isNaN(parsed.getTime())) return '';
    return parsed.toLocaleDateString('en-US', {
        timeZone: 'Asia/Manila',
        month: 'short',
        day: 'numeric',
        year: 'numeric',
    });
}

/**
 * Returns the authenticated user's trips with their incidents, newest first, so
 * the client can repopulate its local history cache on login or app startup.
 * Ownership is scoped to the token's UUID, never a client-supplied id.
 */
router.get('/sync/history', requireAuth, async (req: AuthenticatedRequest, res: Response) => {
    try {
        const userId = String(req.auth?.userId ?? '').trim();
        if (!userId) {
            return res.status(401).json({ success: false, message: 'Authentication required.' });
        }

        const { data: trips, error } = await supabase
            .from('trips')
            .select('id,user_id,start_time,end_time,status,origin,destination,created_at,trip_incidents(id,trip_id,user_id,description,time,incident_type,confidence,device_timestamp,is_synced,email_sent,created_at)')
            .eq('user_id', userId)
            .order('start_time', { ascending: false })
            .limit(200);

        if (error) {
            console.error('[sync] History fetch error:', error);
            return res.status(500).json({ success: false, message: 'Failed to load trip history.' });
        }

        const rows = (trips ?? []).map((trip: Record<string, unknown>) => {
            const { trip_incidents, ...rest } = trip;
            return { ...rest, incidents: Array.isArray(trip_incidents) ? trip_incidents : [] };
        });

        return res.json({ success: true, trips: rows });
    } catch (err: unknown) {
        console.error('[sync] Unexpected history error:', err);
        return res.status(500).json({ success: false, message: 'Server error while loading history.' });
    }
});

export default router;