# DEMO script -- runs ONLY with --demo-fake (offline scripted door, no phone, answers scripted)
use line=test
act call peer
expect line.status==connected within 5
assert call.state==active for 2
act hangup
note call finished cleanly
expect line.status==connected within 5
