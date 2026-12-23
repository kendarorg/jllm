package org.kendar.llm.harness.workflows;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Set;

/**
 * What the workflows engine offers to front ends (chat, command line, web). Every call is made for a user; a user
 * sees only their own flows, the global flows their roles allow, and only the runs they started. Views are plain JSON
 * so this module has no dependency on the engine.
 *
 * <p>Run view: {@code runId, status, flow, pending (question), result, error, parentRunId}. Question: {@code key,
 * kind (see QuestionKind), title, text, options[{value,label}], min, max, required, who, pattern, facts}.
 */
public interface WorkflowApi {

    /** The three ways a person can be asked something. */
    enum QuestionKind { TEXT, SINGLE, MULTI }

    /** Run states. */
    enum RunStatus { PENDING, RUNNING, WAITING, COMPLETED, FAILED, CANCELLED }

    /**
     * @return {@code [{scope, name, roles[], canEdit, sharedWithYou}]}: the flows the user may run, both scopes,
     * labelled. Administrators see every global flow; {@code sharedWithYou} is false when that is the only reason.
     */
    JsonNode list(String user, Set<String> roles);

    /** The save-time checks without saving: {@code {errors:[text]}}, empty when the flow could be saved. */
    JsonNode validate(String user, Set<String> roles, String scope, JsonNode flow);

    /**
     * What the editor offers: {@code {actions:[{name, asks, roles[]}], choosers:[{name, asks}], canManageGlobal}}.
     */
    JsonNode catalog(String user, Set<String> roles);

    /** The definition of a flow the user may see; {@code scope} may be null when the name is unambiguous. */
    JsonNode flow(String user, Set<String> roles, String name, String scope);

    /** Names of the inputs a flow expects. */
    List<String> inputs(String user, Set<String> roles, String name, String scope);

    /**
     * The tool limit of a flow (or of a catalogue task, named {@code task:<name>}) the user may see:
     * {@code {scope, name, allowedTools: [pattern] | null, disabledTools: [pattern], canEditAllowed}}.
     * {@code allowedTools} is the administrator's limit stored in the definition (null = none); {@code disabledTools}
     * are the tools this user switched off for themselves. A run may use the tools of the user's role that the limit
     * lets through, minus the switched-off ones.
     */
    JsonNode toolSettings(String user, Set<String> roles, String name, String scope);

    /**
     * Replaces the tools the user switched off for the flow (or task, {@code task:<name>}): the user's own list only,
     * the administrator's {@code allowedTools} is never touched. {@code disabledTools} is a list of tool name patterns.
     */
    void setDisabledTools(String user, Set<String> roles, String name, String scope, JsonNode disabledTools);

    /** Saves a flow in place after the save-time checks; global flows need the administrator role. */
    void save(String user, Set<String> roles, String scope, JsonNode flow);

    void delete(String user, Set<String> roles, String scope, String name);

    /** Copies a global flow into the user's own space. */
    JsonNode copy(String user, Set<String> roles, String name, String newName);

    /**
     * @return {@code [{scope, name, version, description, vars[], roles[], canEdit, sharedWithYou}]}: the reusable tasks
     * of the catalogue the user may run, both scopes, labelled like {@link #list}.
     */
    JsonNode tasks(String user, Set<String> roles);

    /** The definition of a catalogue task the user may see; {@code scope} may be null when the name is unambiguous. */
    JsonNode task(String user, Set<String> roles, String name, String scope);

    /** The save-time checks of a task without saving: {@code {errors:[text]}}. */
    JsonNode validateTask(String user, Set<String> roles, String scope, JsonNode task);

    /**
     * Saves a catalogue task after the save-time checks; global tasks need the administrator role. A changed task must
     * carry a higher {@code version} than the stored one.
     */
    void saveTask(String user, Set<String> roles, String scope, JsonNode task);

    void deleteTask(String user, Set<String> roles, String scope, String name);

    /**
     * Stores a run of one catalogue task, with values for its declared variables, and returns its view (status pending)
     * without walking it; {@link #proceed} walks it. {@code version} (may be null) is the version the caller expects.
     */
    JsonNode prepareTaskRun(String user, Set<String> roles, String name, String scope, Integer version, JsonNode vars);

    /** Starts a run as the user. {@code chatHistory} (may be null) is copied in as optional context. */
    JsonNode start(String user, Set<String> roles, String name, String scope, JsonNode input, JsonNode chatHistory);

    /** Stores a new run and returns its view (status pending) without walking it; {@link #proceed} walks it. */
    JsonNode prepareStart(String user, Set<String> roles, String name, String scope, JsonNode input);

    /** Records the answer of a waiting run without walking it; {@link #proceed} walks it. */
    void prepareAnswer(String user, Set<String> roles, String runId, JsonNode answer);

    /** Walks a run made by prepareStart or prepareAnswer, on the calling thread; returns the run's view afterwards. */
    JsonNode proceed(String user, Set<String> roles, String runId);

    /** Answers the open question of a run; a refused answer throws and leaves the question open. */
    JsonNode answer(String user, Set<String> roles, String runId, JsonNode answer);

    /** Sends a customer request (see the flow's {@code accepts}). */
    JsonNode request(String user, Set<String> roles, String runId, String kind, JsonNode payload);

    void cancel(String user, Set<String> roles, String runId);

    JsonNode runs(String user, Set<String> roles);

    /** Runs of the user that wait for an answer. */
    JsonNode waiting(String user, Set<String> roles);

    JsonNode run(String user, Set<String> roles, String runId);

    JsonNode history(String user, Set<String> roles, String runId);

    /**
     * System task, for the host's scheduler (never a user call): ends every waiting run whose waiting time passed; the
     * step takes its timeout path or fails. With several nodes on one store only one node does it per {@code period}.
     *
     * @param period how often the host calls it
     * @return {@code [{runId, user, status, waiting}]}: the runs walked, with their owner's number of waiting runs
     * @throws RunsDisabledException while runs are switched off (nothing is walked; call again later)
     */
    JsonNode expireWaiting(java.time.Duration period);

    /**
     * System task, for the host's scheduler: continues the runs left pending or running by a process that stopped.
     * {@code atStart} (once, when the host starts) takes this node's own runs; every call takes the runs of nodes that
     * are no longer alive, on one node per {@code period}. A run another live node walks is never taken.
     *
     * @return the runs walked, as for {@link #expireWaiting}
     * @throws RunsDisabledException while runs are switched off (nothing is walked; call again later, still at start)
     */
    JsonNode recoverRuns(boolean atStart, java.time.Duration period);
}
