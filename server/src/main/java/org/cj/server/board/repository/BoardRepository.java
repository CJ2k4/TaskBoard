package org.cj.server.board.repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import jakarta.persistence.LockModeType;

import org.cj.server.board.entity.Board;

/** Data access for {@link Board}. */
public interface BoardRepository extends JpaRepository<Board, UUID> {

    /**
     * Boards by id, newest first. Backs {@code GET /api/boards}: since M4 the visible set is
     * "boards I'm an active member of", so the ids come from {@code board_membership} rather
     * than from an owner column.
     */
    List<Board> findByIdInOrderByCreatedAtDesc(Collection<UUID> ids);

    /** The board a shareable invite link resolves to (M6). Empty if the token is unknown/disabled. */
    Optional<Board> findByInviteToken(UUID inviteToken);

    /**
     * Take the board's next event number. The UPDATE row-locks the board until the transaction
     * ends, so numbers are handed out in commit order; a rollback undoes it, leaving no gap.
     */
    @Query(value = "UPDATE board SET event_seq = event_seq + 1 WHERE id = :id RETURNING event_seq",
           nativeQuery = true)
    Long nextEventSeq(UUID id);

    /** The board, row-locked until the transaction ends. Backs {@code BoardService.requireBoardWrite}. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select b from Board b where b.id = :id")
    Optional<Board> findByIdForUpdate(UUID id);
}
