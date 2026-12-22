---- MODULE Database ----
EXTENDS Naturals, Sequences
CONSTANT Plan
VARIABLES pc, pending, visible
Init == pc = 1 /\ pending = 0 /\ visible = 0
Step(name) == pc \in 1..Len(Plan) /\ Plan[pc] = name /\ pc' = pc + 1
Next ==
    \/ /\ Step("open") /\ UNCHANGED <<pending, visible>>
    \/ /\ pc \in 1..Len(Plan) /\ Plan[pc] = "perform" /\ pending = 0
       /\ pending' = 1 /\ UNCHANGED <<pc, visible>>
    \/ /\ Step("perform") /\ pending = 1 /\ pending' = 2 /\ UNCHANGED visible
    \/ /\ Step("publish") /\ visible' = pending /\ UNCHANGED pending
    \/ /\ Step("finish") /\ UNCHANGED <<pending, visible>>
    \/ /\ pc' = 0 /\ pending' = 0 /\ UNCHANGED visible
Safe == visible \in {0, 2} /\ (pc = Len(Plan) + 1 => visible = 2)
====
