"""Convert MediaPipe's face models (TFLite, NHWC) into plain ONNX (NCHW) for LightCraft's interpreter.
Only the ops these models use. Usage: tfl2onnx.py in.tflite out.onnx [outputs...]"""
import sys, numpy as np, tflite, onnx
from onnx import helper, numpy_helper, TensorProto
src, dst = sys.argv[1], sys.argv[2]
buf = open(src,'rb').read()
m = tflite.Model.GetRootAsModel(buf, 0)
g = m.Subgraphs(0)
OPS = {v:k for k,v in tflite.BuiltinOperator.__dict__.items() if not k.startswith('_')}
def tensor(i): return g.Tensors(i)
def shape(i): return [int(v) for v in tensor(i).ShapeAsNumpy()]
def data(i):
    t = tensor(i); b = m.Buffers(t.Buffer())
    if b.DataLength() == 0: return None
    raw = b.DataAsNumpy().tobytes()
    dt = {tflite.TensorType.FLOAT32: np.float32, tflite.TensorType.FLOAT16: np.float16, tflite.TensorType.INT32: np.int32}[t.Type()]
    return np.frombuffer(raw, dtype=dt).reshape(shape(i)).copy()
alias = {}
const = {}   # tflite tensor index -> numpy (float32)
nodes, inits = [], []
def name(i): return f"t{i}"
casts = []
def init(arr, nm):
    arr = arr.astype(np.float32)
    h = arr.astype(np.float16)
    if np.array_equal(h.astype(np.float32), arr):
        # exact in half precision (MediaPipe's weights are float16): stored so, widened by a Cast
        inits.append(numpy_helper.from_array(h, nm + '_h'))
        casts.append(helper.make_node('Cast', [nm + '_h'], [nm], to=TensorProto.FLOAT))
    else:
        inits.append(numpy_helper.from_array(arr, nm))
    return nm
def get_const(i):
    if i in const: return const[i]
    d = data(i)
    if d is not None: const[i] = d.astype(np.float32) if d.dtype == np.float16 else d
    return const.get(i)
def same_pads(inp, k, s):
    out = -(-inp // s); tot = max((out - 1) * s + k - inp, 0); return tot // 2, tot - tot // 2
def act(code, out, outname):
    if code == 0: return outname
    if code == 1: nodes.append(helper.make_node('Relu', [outname + '_pre'], [outname])); return outname
    raise SystemExit(f'activation {code}')
def emit_out(fused, onnx_out):
    return onnx_out + '_pre' if fused else onnx_out
for k in range(g.OperatorsLength()):
    op = g.Operators(k); oc = m.OperatorCodes(op.OpcodeIndex())
    code = OPS[max(oc.BuiltinCode(), oc.DeprecatedBuiltinCode())]
    ins = [op.Inputs(j) for j in range(op.InputsLength())]; out = op.Outputs(0)
    if code == 'DEQUANTIZE':
        const[out] = get_const(ins[0]).astype(np.float32); continue
    if code in ('CONV_2D', 'DEPTHWISE_CONV_2D'):
        o = (tflite.Conv2DOptions if code == 'CONV_2D' else tflite.DepthwiseConv2DOptions)(); t = op.BuiltinOptions(); o.Init(t.Bytes, t.Pos)
        w = get_const(ins[1]); b = get_const(ins[2]) if len(ins) > 2 and ins[2] >= 0 else None
        _, H, W, C = shape(ins[0]); kh, kw = w.shape[1], w.shape[2]; sh, sw = o.StrideH(), o.StrideW()
        if code == 'CONV_2D': wo = w.transpose(0, 3, 1, 2); group = 1
        else: wo = w.transpose(3, 0, 1, 2); group = C  # [1,kh,kw,C*m] -> [C*m,1,kh,kw]
        if o.Padding() == tflite.Padding.SAME: (pt, pb), (pl, pr) = same_pads(H, kh, sh), same_pads(W, kw, sw)
        else: pt = pb = pl = pr = 0
        wn = init(wo, f'w{k}'); inputs = [name(ins[0]), wn] + ([init(b, f'b{k}')] if b is not None else [])
        fused = o.FusedActivationFunction()
        nodes.append(helper.make_node('Conv', inputs, [emit_out(fused, name(out))], kernel_shape=[kh, kw], strides=[sh, sw], pads=[pt, pl, pb, pr], group=group))
        act(fused, out, name(out)); continue
    if code == 'PRELU':
        a = get_const(ins[1]).reshape(-1, 1, 1)
        nodes.append(helper.make_node('PRelu', [name(ins[0]), init(a, f'a{k}')], [name(out)])); continue
    if code == 'ADD':
        o = tflite.AddOptions(); t = op.BuiltinOptions(); o.Init(t.Bytes, t.Pos); fused = o.FusedActivationFunction()
        nodes.append(helper.make_node('Add', [name(ins[0]), name(ins[1])], [emit_out(fused, name(out))])); act(fused, out, name(out)); continue
    if code == 'RELU':
        nodes.append(helper.make_node('Relu', [name(ins[0])], [name(out)])); continue
    if code == 'LOGISTIC':
        nodes.append(helper.make_node('Sigmoid', [name(ins[0])], [name(out)])); continue
    if code == 'MAX_POOL_2D':
        o = tflite.Pool2DOptions(); t = op.BuiltinOptions(); o.Init(t.Bytes, t.Pos)
        _, H, W, C = shape(ins[0]); kh, kw, sh, sw = o.FilterHeight(), o.FilterWidth(), o.StrideH(), o.StrideW()
        if o.Padding() == tflite.Padding.SAME: (pt, pb), (pl, pr) = same_pads(H, kh, sh), same_pads(W, kw, sw)
        else: pt = pb = pl = pr = 0
        nodes.append(helper.make_node('MaxPool', [name(ins[0])], [name(out)], kernel_shape=[kh, kw], strides=[sh, sw], pads=[pt, pl, pb, pr])); continue
    if code == 'PAD':
        p = get_const(ins[1]); _, H, W, C = shape(ins[0])
        if p[1].any() or p[2].any() or p[0].any() or p[3][0]:
            raise SystemExit(f'spatial pad {p.tolist()}')
        cout = C + int(p[3][1]); e = np.zeros((cout, C, 1, 1), np.float32); e[np.arange(C), np.arange(C)] = 1
        # channel zero padding: a 1x1 convolution that copies the channels (exact)
        nodes.append(helper.make_node('Conv', [name(ins[0]), init(e, f'p{k}')], [name(out)], kernel_shape=[1, 1], strides=[1, 1], pads=[0, 0, 0, 0], group=1)); continue
    if code == 'RESHAPE':
        alias[out] = alias.get(ins[0], ins[0]); continue
    if code == 'CONCATENATION':
        # (the detector's heads are read before their reshapes: the caller decodes NCHW maps)
        continue
    raise SystemExit(f'unsupported {code}')
# outputs: the given tensor names (tflite) or the graph's outputs
want = sys.argv[3:]
idx = {tensor(i).Name().decode(): i for i in range(g.TensorsLength())}
outs = [idx[n] for n in want] if want else [g.Outputs(i) for i in range(g.OutputsLength())]
outs = [alias.get(o, o) for o in outs]
produced = {o for n in nodes for o in n.output}
inp = g.Inputs(0); _, H, W, C = shape(inp)
# keep only the nodes needed for the outputs
need = {name(o) for o in outs}; keep = []
nodes = casts + nodes
for n in reversed(nodes):
    if any(o in need for o in n.output): keep.append(n); need |= set(n.input)
keep.reverse()
used = {i for n in keep for i in n.input}
graph = helper.make_graph(keep, 'mediapipe', [helper.make_tensor_value_info(name(inp), TensorProto.FLOAT, [1, C, H, W])],
    [helper.make_tensor_value_info(name(o), TensorProto.FLOAT, [shape(o)[0], shape(o)[3], shape(o)[1], shape(o)[2]]) for o in outs], [t for t in inits if t.name in used])
model = helper.make_model(graph, opset_imports=[helper.make_opsetid('', 13)], producer_name='lightcraft-tfl2onnx')
model.ir_version = 8
onnx.checker.check_model(model); onnx.save(model, dst)
print('saved', dst, [name(o) for o in outs], 'nodes', len(keep))
