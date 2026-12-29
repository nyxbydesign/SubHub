package com.subhub.app.points;

import android.content.Context;

import com.subhub.app.penance.PenanceManager;
import com.subhub.app.remote.ExtraTimeRequests;
import com.subhub.app.remote.RemoteProtocol;
import com.subhub.app.remote.RemoteStore;
import com.subhub.app.security.SubFeaturePolicy;
import com.subhub.app.tasks.TaskRuntime;

import java.util.List;
import java.util.Map;

/** Device-side adapters for approved rewards. Only durable application can be acknowledged. */
public final class PointsEffects {
    public enum Result { APPLIED, WAITING, UNAVAILABLE }

    private PointsEffects() { }

    public static Map<String, String> appOptions(Context context, RemoteStore.Peer peer) {
        return ExtraTimeRequests.pointsApps(context, peer);
    }

    public static Result appTime(Context context, RemoteStore.Peer peer, String requestId,
            List<String> packages, int minutes, String subLocalDate, String subZone) {
        return ExtraTimeRequests.applyPointsGrant(context, peer, requestId, packages, minutes,
                subLocalDate, subZone) ? Result.APPLIED : Result.UNAVAILABLE;
    }

    public static Result forgiveTask(Context context, RemoteStore.Peer peer, String requestId,
            String occurrenceId) throws Exception {
        if (peer.localRole != RemoteProtocol.Role.SUB) throw new SecurityException("Sub effect required");
        TaskRuntime tasks = TaskRuntime.get(context);
        synchronized (SubFeaturePolicy.LOCK) {
            synchronized (tasks.authorityLock()) {
                if (tasks.isPointsTaskForgiven(peer, occurrenceId, requestId)) return Result.APPLIED;
                if (!tasks.preparePointsTaskForgiveness(peer, occurrenceId, requestId)) return Result.UNAVAILABLE;
                String scopedOccurrence = peer.identity + "_" + peer.generation + ":" + occurrenceId;
                PenanceManager wallet = new PenanceManager(context);
                if (wallet.waivePointsTaskFailure(scopedOccurrence) == PenanceManager.TaskTributeWaiver.WAITING_FOR_CHECKOUT)
                    return Result.WAITING;
                if (!tasks.forgivePointsTask(peer, occurrenceId, requestId))
                    return Result.WAITING; // Wallet may already have changed. Keep the reservation for recovery.
                return Result.APPLIED;
            }
        }
    }
}
