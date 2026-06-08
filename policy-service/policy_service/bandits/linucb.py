"""LinUCB contextual bandit — implemented in Week 9."""


class LinUCBPlaceholder:
    """
    Placeholder for Week 9.

    LinUCB assumes E[reward | x, a] = θ_a · x for an arm-specific weight vector.
    The UCB bonus comes from confidence in θ_a via the A_a matrix inverse.

    Context features (Week 9):
      - embedding(prompt) PCA-reduced to 32-d
      - log(prompt_length)
      - task_type one-hot
      - tenant_tier one-hot

    Implementation will use mabwiser's LinUCB if it lands cleanly;
    otherwise hand-rolled (~30 lines of NumPy).
    """

    def decide(self, *args: object, **kwargs: object) -> None:
        raise NotImplementedError("LinUCB is implemented in Week 9")
