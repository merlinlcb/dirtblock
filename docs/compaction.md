# Trimming the change log: a design to decide on

Status: **not built.** This needs your decision before any work starts.

## The problem

Every home keeps every change from every home, forever, in `changes.log`. A home that was
away asks for what it is missing and gets it from the log. A new home replays the whole log
on top of the seed world.

How fast it grows: the soak test (two homes, one random action every half second, plus a
hopper chain) wrote 820 KB in 6 minutes. That is about 1.5 KB per action, and hopper moves are
a large part of it. Real play is slower, but a busy item sorter alone can add hundreds of MB a
month. The log is also read in full when the sync service starts.

## What can never be dropped

- **Governance**: host lists, plugin proposals and votes, long-split votes. These are signed,
  and a joining home checks the signatures. They are small, so keep all of them.
- **Anything a home that is still away might need.** A home can only catch up from changes
  it does not have yet. A change can be trimmed only once every known home holds it, or once
  that home has been gone longer than the long-split limit (1 week). After a week away a
  home goes through the long-split vote anyway.

## Options

### A. Drop changes that later changes replaced (smallest step)

A block change is replaced by a later change to the same block. Once every home holds both,
the earlier one is dead weight. The same goes for sign text, entity positions and player saves.

- Container changes are differences ("slot 3: 10 stone → 6 stone"), not full contents, so
  they cannot simply be dropped. Either keep them, or write a full snapshot of the container
  every N changes and drop the differences before it.
- Gain: large for builds that get changed a lot and for farms. Small for hoppers unless
  container snapshots are added.
- Risk: low. The rule is local and easy to test ("same block, newer stamp, every home has
  both").

### B. Snapshots: a world save signed off by the homes, plus the log after it

From time to time (e.g. at the nightly check, once the copies match) every home agrees on
"the world as of stamp S". A new home downloads that world, a backup zip it can check against
the digests the other homes publish, and only replays changes after S. Everything before S
except governance can go, once every home is past S.

- Gain: the log stays at about one snapshot period.
- Cost: joiners download a world (tens to hundreds of MB) instead of starting from the
  seed. Needs the same signed-digest checks as plugin downloads.
- Risk: medium. "Every home agrees" needs a vote or a quorum like the plugin approvals.

### C. Store hopper moves differently (makes either option cheaper)

Group a container's machine moves into one change per container per second, instead of one
per move. Fewer, larger changes. This works with A and B, and on its own would cut hopper
traffic about 8×, since a hopper moves 2.5 items a second.

## Recommendation

Start with **C** (simple, no new agreements between homes). Then **A** for block, sign and
entity changes, keeping all container changes. Leave **B** until a world actually has a
log large enough to matter. B also changes how joining works, and that is your decision.

## Questions for you

1. Is it all right for joiners to download a world snapshot instead of starting from the seed?
2. How long should a home keep changes it has already passed on? (Proposed: until every home
   has them, or 1 week, whichever comes first.)
3. Is grouping hopper moves to once a second acceptable? Another home would see a sorter's
   contents up to 1 s late.
