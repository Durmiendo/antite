---- MODULE Concurrent ----
EXTENDS Naturals, Sequences
CONSTANT Plan, Guard
Actors == {1, 2}
End == Len(Plan) + 1
VARIABLES pc, synced, verified, index, publishing, pinned, original, stale, key, recovering
vars == <<pc, synced, verified, index, publishing, pinned, original, stale, key, recovering>>
Init == /\ pc = [i \in Actors |-> 1] /\ synced = {} /\ verified = {}
        /\ index = {} /\ publishing = 0 /\ pinned = {}
        /\ original = Actors /\ stale = {} /\ key = [active |-> 0, boxes |-> [i \in Actors |-> 0]] /\ recovering = FALSE
Advance(i) == pc' = [pc EXCEPT ![i] = @ + 1]
At(i, action) == pc[i] \in 1..Len(Plan) /\ Plan[pc[i]] = action
Rewrap(kept) ==
    [active |-> 1 - key.active,
     boxes |-> [i \in Actors |-> IF i \in kept THEN 1 - key.active ELSE key.boxes[i]]]
Work(i) ==
    /\ UNCHANGED recovering
    /\ \/ /\ At(i, "inspect") /\ Advance(i) /\ stale' = stale \ {i}
          /\ UNCHANGED <<synced, verified, index, publishing, pinned, original>>
       \/ /\ At(i, "copy") /\ Advance(i)
          /\ UNCHANGED <<synced, verified, index, publishing, pinned, original, stale>>
       \/ /\ At(i, "sync") /\ Advance(i) /\ synced' = synced \cup {i}
          /\ UNCHANGED <<verified, index, publishing, pinned, original, stale>>
       \/ /\ At(i, "verify") /\ i \in synced /\ Advance(i) /\ verified' = verified \cup {i}
          /\ UNCHANGED <<synced, index, publishing, pinned, original, stale>>
       \/ /\ At(i, "publish") /\ i \notin stale /\ publishing = 0 /\ publishing' = i
          /\ UNCHANGED <<pc, synced, verified, index, pinned, original, stale>>
       \/ /\ publishing = i /\ Advance(i) /\ index' = index \cup {i} /\ publishing' = 0
          /\ UNCHANGED <<synced, verified, pinned, original, stale>>
       \/ /\ At(i, "finish") /\ i \notin pinned /\ publishing = 0
          /\ i \in index /\ i \notin stale /\ pinned' = pinned \cup {i}
          /\ UNCHANGED <<pc, synced, verified, index, publishing, original, stale>>
       \/ /\ i \in pinned /\ Advance(i) /\ pinned' = pinned \ {i}
          /\ original' \in {original, original \ {i}}
          /\ UNCHANGED <<synced, verified, index, publishing, stale>>
       \/ /\ pc[i] \in 1..Len(Plan) /\ publishing # i /\ i \notin pinned
          /\ pc' = [pc EXCEPT ![i] = End]
          /\ UNCHANGED <<synced, verified, index, publishing, pinned, original, stale>>
    /\ key' = IF At(i, "sync") /\ pc'[i] = pc[i] + 1 THEN [key EXCEPT !.boxes[i] = key.active] ELSE key
Remove(i) ==
    /\ i \in index \cap original /\ publishing = 0 /\ (~Guard \/ i \notin pinned)
    /\ index' = index \ {i} /\ key' = Rewrap(synced \ {i})
    /\ UNCHANGED <<pc, synced, verified, publishing, pinned, original, stale, recovering>>
Rotate ==
    /\ publishing = 0 /\ key' = Rewrap(synced)
    /\ UNCHANGED <<pc, synced, verified, index, publishing, pinned, original, stale, recovering>>
Relock ==
    /\ publishing = 0 /\ stale' = Actors
    /\ UNCHANGED <<pc, synced, verified, index, publishing, pinned, original, key, recovering>>
Crash ==
    /\ recovering' = TRUE /\ pc' = [i \in Actors |-> End]
    /\ index' \in IF publishing = 0 THEN {index} ELSE {index, index \cup {publishing}}
    /\ publishing' = 0 /\ pinned' = {} /\ stale' = Actors
    /\ UNCHANGED <<original, synced, verified, key>>
Recover ==
    /\ recovering /\ synced' = index /\ verified' = index /\ recovering' = FALSE
    /\ UNCHANGED <<pc, index, publishing, pinned, original, stale, key>>
Next == Crash \/ Recover \/ (~recovering /\ (Rotate \/ Relock \/ (\E i \in Actors : Work(i) \/ Remove(i))))
Safe == /\ Actors \ original \subseteq index
        /\ pinned \subseteq index
        /\ index \subseteq verified /\ verified \subseteq synced
        /\ (publishing # 0 => publishing \in verified)
        /\ (\A i \in index : key.boxes[i] = key.active)
Spec == Init /\ [][Next]_vars /\ WF_vars(Recover)
        /\ (\A i \in Actors : WF_vars(Work(i)))
Resumes == /\ (recovering ~> ~recovering)
           /\ (\A i \in Actors : <>(pc[i] = End))
====
