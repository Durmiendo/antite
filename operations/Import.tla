---- MODULE Import ----
EXTENDS Naturals, Sequences
CONSTANT Plan
VARIABLES pc, file, verified, index, original
vars == <<pc, file, verified, index, original>>
Init == /\ pc = 1 /\ file = "absent" /\ verified = FALSE /\ index = "absent" /\ original = TRUE
Step(name) == /\ pc \in 1..Len(Plan) /\ Plan[pc] = name /\ pc' = pc + 1
Next ==
    \/ /\ Step("inspect") /\ UNCHANGED <<file, verified, index, original>>
    \/ /\ pc \in 1..Len(Plan) /\ Plan[pc] = "copy" /\ file = "absent"
       /\ file' = "partial" /\ UNCHANGED <<pc, verified, index, original>>
    \/ /\ Step("copy") /\ file = "partial" /\ file' = "written"
       /\ UNCHANGED <<verified, index, original>>
    \/ /\ Step("sync") /\ file = "written" /\ file' = "durable"
       /\ UNCHANGED <<verified, index, original>>
    \/ /\ Step("verify") /\ file = "durable" /\ verified' = TRUE
       /\ UNCHANGED <<file, index, original>>
    \/ /\ pc \in 1..Len(Plan) /\ Plan[pc] = "publish" /\ index = "absent"
       /\ index' = "visible" /\ UNCHANGED <<pc, file, verified, original>>
    \/ /\ Step("publish") /\ index = "visible" /\ index' = "durable"
       /\ UNCHANGED <<file, verified, original>>
    \/ /\ Step("finish") /\ original' \in BOOLEAN /\ UNCHANGED <<file, verified, index>>
    \/ /\ pc # 0 /\ pc' = 0
       /\ index' \in IF index = "visible" THEN {"absent", "durable"} ELSE {index}
       /\ file' \in IF file \in {"partial", "written"} THEN {"absent", "partial", file} ELSE {file}
       /\ UNCHANGED <<verified, original>>
    \/ /\ pc = 0 /\ index = "absent" /\ file' = "absent"
       /\ UNCHANGED <<pc, index, verified, original>>
    \/ /\ pc = 0 /\ UNCHANGED vars
Safe == /\ (pc \in 1..Len(Plan) => CASE Plan[pc] = "sync" -> file = "written"
                                          [] Plan[pc] = "verify" -> file = "durable"
                                          [] OTHER -> TRUE)
        /\ (index # "absent" => verified /\ file = "durable")
        /\ (~original => index = "durable")
        /\ (pc = Len(Plan) + 1 => index = "durable")
====
