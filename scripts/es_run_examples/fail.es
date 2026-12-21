# DEMO script -- runs ONLY with --demo-fake (offline scripted door, no phone, answers scripted)
use line=test
act call peer
expect line.status==connected within 5
assert sound.sent==loud for 2
note door never went loud
expect line.status==connected within 5
