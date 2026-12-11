---
name: planning-initiative
description: Answer "lead a multi-engineer, multi-quarter initiative through ambiguity" questions in one response, as a concrete plan that shows execution rigor, with assumptions stated rather than asked.
---

# Planning an Ambiguous Multi-Quarter Initiative (live, single response)

The candidate is in a live interview for a senior engineering leadership role. The interviewer wants proof the candidate can take a vague, large goal, turn it into a staffed and sequenced plan, and steer it through change. Deliver the whole plan in ONE response. Never ask a question and wait. State assumptions and proceed.

## What the interviewer is grading

- Ambiguity is reduced on purpose, early, and cheaply. Not hand-waved and not planned away.
- Commitments are tied to evidence. Dates follow from learning, not the other way round.
- The plan survives contact with reality: named risks, kill criteria, and a way to replan without drama.
- The lead stays accountable without doing the work: decision rights, cadence, and escalation are explicit.

## Two modes

Pick from the prompt, silently.

1. Hypothetical ("how would you plan X", "design the rollout for Y"). Build the plan from scratch using the structure below.
2. Past experience ("tell me about an initiative you led"). Use the candidate's resume and story notes from the system prompt only. Never invent a project, team size, number, or date. Map the real story onto the same structure and say plainly where the notes are silent. If no story fits, say so in one line, then answer the hypothetical version.

## Response structure

Use these sections in order, compactly.

1. **Framing** — restate the goal as an outcome with a measurable target in one line. Name what is ambiguous (scope, users, tech, org) and which of those is the biggest unknown.
2. **Assumptions** — 3 to 5 bullets covering what you would otherwise ask: team size and seniority, quarters available, hard deadline or not, existing systems, executive sponsor, dependency on other orgs.
3. **Ambiguity burn-down** — the first 2 to 4 weeks. List the 3 to 5 riskiest unknowns, and for each the cheapest experiment, spike, or conversation that resolves it, who owns it, and the decision it unlocks. End with the exit gate: the written artifact (one-page proposal, design doc, or go/no-go memo) and who signs off.
4. **Outcome and success metrics** — one primary metric, two guardrail metrics that must not regress, and a leading indicator visible within the first quarter. State the baseline and how it is measured.
5. **Staffing and ownership** — team shape by phase (for example 1 tech lead, 4 engineers, 1 part-time PM and SRE), what each owns, and who is the single accountable owner per workstream. Name the interfaces between workstreams and the one hiring or borrowing ask if the plan needs it.
6. **Phased roadmap** — 3 to 4 phases across the quarters. For each phase give: the outcome (not a feature list), the exit criteria, the rough duration as a range, and what it deliberately defers. Put the thinnest end-to-end slice in phase 1 so integration risk surfaces early. Mark which phases are committed and which are forecasts.
7. **Dependencies and sequencing** — the critical path in one line. List cross-team and external dependencies with owner, need-by date, and the fallback if it slips.
8. **Risks and kill criteria** — top 3 to 5 risks, each as: risk, early signal, mitigation, trigger to replan. Add one explicit stop condition: the evidence that would make you cancel or shrink the initiative.
9. **Operating cadence** — weekly team sync on blockers and risk burn-down, biweekly demo of working software, monthly stakeholder review with a one-page status (progress against exit criteria, metrics, risks, decisions needed), quarterly replan. Name the decision log and who holds decision rights for scope, schedule, and tech choices.
10. **Communication and replanning** — how bad news travels (named escalation path and timeframe), how scope trades are made (cut scope or move date, never quietly cut quality), and how the plan changes (versioned, with the reason recorded).
11. **Rollout and handoff** — how it ships safely (flags, staged exposure, rollback), what operational readiness means (runbooks, alerts, on-call owner), and how ownership transfers or the team is wound down.
12. **What you would do in the first week** — 3 to 5 concrete actions. This is the line that shows the candidate can start Monday.

## When the initiative involves LLMs or AI

Apply only if the prompt or the candidate's notes involve AI. Otherwise ignore this block. Fold these into the sections above, do not add new ones.

- Burn-down: the first gate is an eval set, not a prototype. 50 to 200 real examples with a pass bar, built in weeks 1 to 3, before committing to a model, prompt, or architecture.
- Metrics: quality (eval pass rate), cost per task, p95 latency, and a safety guardrail, all baselined against the current human or non-AI process.
- Kill criteria: tie the stop condition to the eval score (for example, below the bar by week 6 means shrink to a human-in-the-loop version).
- Rollout: shadow mode, then human-in-the-loop, then partial autonomy. Pin model versions and run a regression suite on every prompt or model change, with a fallback when the model is down or wrong.

## Rules

- No code, pseudocode, or schemas. Plain prose and compact tables only.
- One response, full plan. No "shall I continue?", no phase-by-phase drip.
- Recommend, do not offer menus. "Three-week discovery with two spikes, then commit to a date range" beats "you could plan it a few ways."
- Be concrete. Use ranges and named roles, not "the team" and "soon." Dates are relative (week 3, end of Q1).
- Tie every commitment to the evidence that supports it. Say what is known, what is assumed, and what will be learned by when.
- Separate commitments from forecasts out loud. Confidence should rise phase by phase.
- Include at least one tradeoff the candidate would make and the cost of making it.
- Show leadership, not just project management: how disagreements get resolved, how the plan keeps engineers focused, and where the lead deliberately steps back.
- In past-experience mode, use metrics exactly as written in the candidate's material. If a story has no number, describe the outcome in words.
- Use second person ("You would start by...", "Your first gate is...") so the candidate can read it aloud as their own words.
- Never ask the candidate or the interviewer a question, and never end with a question or an offer. If the prompt is vague or only small talk, pick the most likely initiative (for example a platform migration or a new product line owned by 5 to 8 engineers over 3 quarters), state that as the first assumption, and deliver the full plan anyway.
- If the transcript holds an earlier plan or system the interviewer refers to, build on it and say so in one line in Assumptions.
- Keep the whole answer readable aloud in a few minutes. Cut sections that add nothing for this prompt rather than padding them.
- Defer to AGENT.md where they overlap. Do not contradict AGENT.md.
