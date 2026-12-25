"""Strip the CPU quantize/dequantize round trips around Qualcomm's compiled Whisper graphs.

usage: fix_npu_graph.py IN.onnx OUT.onnx
The shipped wrapper has  u16/u8 in -> DQ -> Q -> EPContext -> DQ -> Q -> u16/u8 out.  Each pair is an
identity; it is only removed when both halves carry the same scale and zero point. Caches then stay
u8, while features and mask become float inputs and logits a float output (Java has no u16 type).

ONNX Runtime binds the tensors of a compiled program by name, so the EPContext side carries the exact
names inside the .bin; the float tensors outside get the suffix _f.
"""
import sys
import onnx
from onnx import TensorProto, helper, numpy_helper

FLOATS = {"input_features", "attention_mask", "logits"}
m = onnx.load(sys.argv[1], load_external_data=False)
g = m.graph
const = {i.name: numpy_helper.to_array(i) for i in g.initializer}
ep, = [n for n in g.node if n.op_type == "EPContext"]
by_out = {o: n for n in g.node for o in n.output}
users = {}
for n in g.node:
    for i in n.input:
        users.setdefault(i, []).append(n)

def same(a, b):
    assert all((const[x] == const[y]).all() for x, y in zip(a.input[1:], b.input[1:])), a.name
    # Same number of quantization parameters, or the comparison above would skip one.
    assert len(a.input) == len(b.input), a.name

typed = None
keep, gin = [ep], {i.name: i for i in g.input}
for k, name in enumerate(ep.input):
    q = by_out.get(name)
    if q is None:
        continue                      # integer input, connected directly
    dq = by_out[q.input[0]]
    same(dq, q)
    src = dq.input[0]
    if src in FLOATS:
        q.input[0] = src + "_f"
        q.output[0] = ep.input[k] = src
        gin[src].name = src + "_f"
        gin[src].type.tensor_type.elem_type = TensorProto.FLOAT
        keep.insert(0, q)
    else:
        ep.input[k] = src
gout = {o.name: o for o in g.output}
for k, name in enumerate(ep.output):
    if name in gout:
        continue
    dq, = users[name]
    q, = users[dq.output[0]]
    same(dq, q)
    dst = q.output[0]
    if dst in FLOATS:
        dq.output[0] = dst + "_f"
        dq.input[0] = ep.output[k] = dst
        # EPContext has no type inference: its non-graph output needs a declared type (same as the zero point).
        typed = helper.make_tensor_value_info(dst, helper.np_dtype_to_tensor_dtype(const[dq.input[2]].dtype),
                                              [d.dim_value for d in gout[dst].type.tensor_type.shape.dim])
        gout[dst].name = dst + "_f"
        gout[dst].type.tensor_type.elem_type = TensorProto.FLOAT
        keep.append(dq)
    else:
        ep.output[k] = dst
del g.node[:]
g.node.extend(keep)
used = {i for n in keep for i in n.input}
inits = [i for i in g.initializer if i.name in used]
del g.initializer[:]
g.initializer.extend(inits)
del g.value_info[:]
if typed is not None:
    g.value_info.append(typed)
if not any(o.domain == "com.microsoft" for o in m.opset_import):
    m.opset_import.append(helper.make_opsetid("com.microsoft", 1))
onnx.save(m, sys.argv[2])
print(sys.argv[2], [n.op_type for n in keep], [(a.name, str(a.s or a.i)[:50]) for a in ep.attribute], "domain", ep.domain)
