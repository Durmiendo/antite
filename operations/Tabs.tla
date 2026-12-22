---- MODULE Tabs ----
EXTENDS Naturals, Sequences
CONSTANT Plan
VARIABLES pc, staged, marker, applied
Init == pc = 1 /\ staged = 0 /\ marker = FALSE /\ applied = 0
Step(name) == pc \in 1..Len(Plan) /\ Plan[pc] = name /\ pc' = pc + 1
Next ==
    \/ /\ Step("prepare") /\ UNCHANGED <<staged, marker, applied>>
    \/ /\ pc \in 1..Len(Plan) /\ Plan[pc] = "stage" /\ staged = 0
       /\ staged' = 1 /\ UNCHANGED <<pc, marker, applied>>
    \/ /\ Step("stage") /\ staged = 1 /\ staged' = 2 /\ UNCHANGED <<marker, applied>>
    \/ /\ Step("publish") /\ marker' = TRUE /\ UNCHANGED <<staged, applied>>
    \/ /\ marker /\ applied < staged /\ applied' = applied + 1 /\ UNCHANGED <<pc, staged, marker>>
    \/ /\ Step("cleanup") /\ applied = staged /\ marker' = FALSE /\ UNCHANGED <<staged, applied>>
    \/ /\ pc' = 0 /\ UNCHANGED <<marker, staged, applied>>
    \/ /\ pc = 0 /\ (~marker \/ applied = staged) /\ marker' = FALSE /\ UNCHANGED <<pc, staged, applied>>
Safe == (marker => staged = 2) /\ (~marker => applied \in {0, 2})
        /\ (pc = Len(Plan) + 1 => applied = 2)
====
