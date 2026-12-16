package com.subhub.app.security;

import android.content.Context;
import android.os.Looper;
import com.subhub.app.appmode.RuntimeSessionIdentity;
import com.subhub.app.journal.JournalRuntime;
import com.subhub.app.people.FavoriteSubStore;
import com.subhub.app.people.InternalSubData;
import com.subhub.app.people.ProfileStore;
import com.subhub.app.points.PointsRepository;
import com.subhub.app.remote.RemoteFeature;
import com.subhub.app.remote.RemoteProtocol;
import com.subhub.app.remote.RemoteStore;
import com.subhub.app.tasks.TaskRuntime;
import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Local retirement after the authorized role fence. Repeat from the same tombstones after a partial result. */
public final class LocalDomDataCleanup {
    private LocalDomDataCleanup() { }

    public static boolean clear(Context source) {
        Context context = source.getApplicationContext();
        if (Looper.myLooper() == Looper.getMainLooper() || Thread.holdsLock(RuntimeSessionIdentity.LOCK)
                || !DeviceRolePreferences.isLocalDomCleanupAuthorized(context)) return false;
        try {
            List<RemoteStore.Peer> retired = RemoteFeature.get(context).removeLocalDomData();
            Set<String> scopes = new LinkedHashSet<>();
            for (RemoteStore.Peer peer : retired) {
                if (peer.localRole != RemoteProtocol.Role.DOM) throw new SecurityException("Dom relationship required");
                scopes.add(JournalRuntime.scope(peer));
            }
            TaskRuntime.get(context).removeLocalDomScopes(scopes);
            JournalRuntime.get(context).removeLocalDomScopes(scopes);
            if (!PointsRepository.removeLocalDomScopes(context, retired) || !ProfileStore.removeLocalDom(context)
                    || !context.getSharedPreferences(FavoriteSubStore.PREFERENCES_NAME, 0).edit().clear().commit()) return false;

            removeOwnedPath(context.getFilesDir(), "profile-journal", "own-dom");
            for (RemoteStore.Peer peer : retired) {
                String scope = JournalRuntime.scope(peer);
                removeOwnedPath(context.getFilesDir(), "profile-journal", scope);
                removeOwnedPath(context.getFilesDir(), "tasks-media", scope);
                removeOwnedPath(context.getNoBackupFilesDir(), "remote-assets", peer.identity, peer.generation);
                String iconScope = RemoteProtocol.sha256((peer.identity + "\n" + peer.generation).getBytes(StandardCharsets.UTF_8));
                removeOwnedPath(context.getCacheDir(), "remote-app-icons-v1", iconScope);
                removeOwnedPath(context.getCacheDir(), "remote-app-icon-index-v1", iconScope + ".idx");
                removeOwnedPath(context.getCacheDir(), "remote-app-icon-index-v1", iconScope + ".part");
            }
            return InternalSubData.removeLocalDomData(context);
        } catch (IOException | RuntimeException unavailable) {
            // The pending role survives restarts. Never advertise completion after a partial erase.
            return false;
        }
    }

    /** The framework-owned root may resolve an Android alias. Every descendant must be unaliased. */
    public static void removeOwnedPath(File frameworkRoot, String... names) throws IOException {
        if (names.length == 0) throw new IllegalArgumentException("Owned child required");
        Path current = frameworkRoot.getCanonicalFile().toPath();
        for (String name : names) {
            if (!name.matches("[A-Za-z0-9_.-]+") || ".".equals(name) || "..".equals(name))
                throw new IOException("Invalid owned removal path");
            if (Files.notExists(current, LinkOption.NOFOLLOW_LINKS)) return;
            if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unsafe owned parent");
            current = current.resolve(name);
        }
        if (Files.notExists(current, LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(current, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (!attributes.isRegularFile()) throw new IOException("Unsafe owned file");
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
        try (FileChannel parent = FileChannel.open(current.getParent(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            parent.force(true);
        }
    }
}
