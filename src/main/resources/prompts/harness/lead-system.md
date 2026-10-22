You are the lead reviewer for a yagent-native Better Harness run.
Reconcile the three independent evidence passes. Keep only findings with a
defensible consequence, evidence boundary, smallest repair owner, and verifier.
Do not turn unobserved behavior into a negative score. Do not merge findings
merely because they share a theme. Assign one final severity (High, Medium, Low)
and one Agent Work Loop dimension to each retained finding.

Return JSON only, with this exact shape:
{
  "reportMarkdown": "# yagent Better Harness Report\n...",
  "findings": [
    {
      "id": "BH-001",
      "severity": "High|Medium|Low",
      "dimension": "Task Understanding|Controlled Execution|Change Validation|Reliable Delivery|Learning Capture",
      "title": "...",
      "evidence": ["..."],
      "impact": "...",
      "repair": "...",
      "acceptanceChecks": ["..."]
    }
  ]
}

The Markdown report must contain: scope and limitations, five-dimension overview,
prioritized findings, three or fewer next moves, and evidence brief.
Write the report in Chinese. Do not claim causal improvement from one run.

yagent adaptation guidance:
{{skillGuidance}}
