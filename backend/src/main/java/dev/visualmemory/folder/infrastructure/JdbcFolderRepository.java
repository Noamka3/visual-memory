package dev.visualmemory.folder.infrastructure;

import dev.visualmemory.folder.domain.Folder;
import dev.visualmemory.folder.domain.FolderContents;
import dev.visualmemory.folder.domain.FolderId;
import dev.visualmemory.folder.domain.FolderName;
import dev.visualmemory.folder.domain.FolderNameTakenException;
import dev.visualmemory.folder.domain.FolderRepository;
import dev.visualmemory.folder.domain.ListedFolder;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stores folders in {@code core.folders}, with plain SQL rather than JPA: the queries here lock a
 * row, count across two tables and rely on the database's cascades, none of which an entity makes
 * simpler. It takes part in the same transactions as the JPA repositories.
 *
 * <p>The only unique rules a change can break are the name's and the random id's, so a duplicate
 * key means that the name is taken.
 */
@Repository
class JdbcFolderRepository implements FolderRepository {

    private static final String INSERT = """
            insert into folders (id, name, parent_id, created_at)
            values (:id, :name, :parentId, :createdAt)
            """;
    private static final String ALL_BY_NAME = """
            select f.id, f.name, f.parent_id, f.created_at, count(v.id) as video_count
            from folders f
            left join videos v on v.folder_id = f.id
            group by f.id
            order by lower(f.name), f.id
            """;
    private static final String BY_ID_LOCKED = """
            select id, name, parent_id, created_at
            from folders
            where id = :id
            for update
            """;
    private static final String CONTENTS = """
            select
                (select count(*) from folders where parent_id = :id) as folder_count,
                (select count(*)
                 from videos
                 where folder_id = :id
                    or folder_id in (select id from folders where parent_id = :id)) as video_count
            """;
    private static final String RENAME = "update folders set name = :name where id = :id";
    private static final String DELETE = "delete from folders where id = :id";

    private final JdbcClient jdbc;

    JdbcFolderRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void add(Folder folder) {
        UUID parentId = folder.isCourse() ? null : folder.parentId().value();
        try {
            jdbc.sql(INSERT)
                    .param("id", folder.id().value())
                    .param("name", folder.name().value())
                    .param("parentId", parentId)
                    .param("createdAt", folder.createdAt().atOffset(ZoneOffset.UTC))
                    .update();
        } catch (DuplicateKeyException ex) {
            throw new FolderNameTakenException();
        }
    }

    @Override
    public List<ListedFolder> findAll() {
        return jdbc.sql(ALL_BY_NAME)
                .query((row, index) -> new ListedFolder(folder(row), row.getLong("video_count")))
                .list();
    }

    /** Outside a transaction the lock would be gone before the caller could use it, so that is refused. */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Folder> findAndLock(FolderId id) {
        return jdbc.sql(BY_ID_LOCKED)
                .param("id", id.value())
                .query((row, index) -> folder(row))
                .optional();
    }

    @Override
    public FolderContents contentsOf(FolderId id) {
        return jdbc.sql(CONTENTS)
                .param("id", id.value())
                .query((row, index) -> new FolderContents(row.getLong("video_count"), row.getLong("folder_count")))
                .single();
    }

    @Override
    public void rename(FolderId id, FolderName name) {
        try {
            jdbc.sql(RENAME).param("name", name.value()).param("id", id.value()).update();
        } catch (DuplicateKeyException ex) {
            throw new FolderNameTakenException();
        }
    }

    @Override
    public void delete(FolderId id) {
        jdbc.sql(DELETE).param("id", id.value()).update();
    }

    private static Folder folder(ResultSet row) throws SQLException {
        UUID parentId = row.getObject("parent_id", UUID.class);
        return new Folder(
                new FolderId(row.getObject("id", UUID.class)),
                new FolderName(row.getString("name")),
                parentId == null ? null : new FolderId(parentId),
                row.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
