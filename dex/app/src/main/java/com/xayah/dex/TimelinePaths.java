package com.xayah.dex;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.util.UUID;

/** Short private paths; Linux sockaddr_un reserves one of its 108 bytes for NUL. */
final class TimelinePaths {
    private TimelinePaths() {}
    static String socket(File work) throws IOException {
        String path=new File(work,"c").getAbsolutePath();
        if(path.getBytes(StandardCharsets.UTF_8).length>=108)
            throw new IOException("timeline_socket_path_too_long");
        return path;
    }
    static File createWork(File root) throws IOException {
        // Fixed-length random names keep all Android user IDs within the socket budget.
        // CREATE_DIRECTORY is exclusive: never reuse an existing recovery directory.
        for(int attempt=0;attempt<32;attempt++) {
            File work=new File(root,"run-"+UUID.randomUUID().toString().replace("-","").substring(0,16));
            socket(work); // Reject before creating a directory or arming the watchdog.
            try { Files.createDirectory(work.toPath(), java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))); return work; }
            catch(FileAlreadyExistsException collision) { /* Generate a fresh name. */ }
        }
        throw new IOException("timeline_work_directory_collision");
    }
    static String failureReason(Throwable failure) {
        String message=failure.getMessage();
        if(failure instanceof IOException && message!=null) {
            if(message.matches("[a-z_]+"))return message;
            // Preserve only our bounded machine-readable freezer reason, never OS paths
            // or account/database contents embedded in arbitrary exception messages.
            if(message.matches("timeline_[a-z_]+:[A-Za-z0-9_]{1,128}"))return message;
        }
        return failure.getClass().getSimpleName();
    }
}
