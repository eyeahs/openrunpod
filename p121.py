"""Export and run the P121 residual on an eight-second native IMU window."""
from pathlib import Path
import argparse
import numpy as np

ASSET = Path(__file__).parent / 'openrunpod-android/app/src/main/assets/p121.bin'


def export(path, out):
    import torch
    state = torch.load(path, weights_only=True)
    assert state['tag'] == 'P121'
    keys = ('normalize.mean', 'normalize.scale', 'normalize.active', 'project.0.weight',
            'project.0.bias', 'readout.0.weight', 'readout.0.bias', 'readout.2.weight', 'readout.2.bias')
    values = np.concatenate([state['state'][key].numpy().ravel() for key in keys])
    assert values.size == 1117 and np.isfinite(values).all()
    out.write_bytes(values.astype('<f4').tobytes())


def correct(base, cells, supports, axes, dt, offset, asset=ASSET):
    from scipy.signal import fftconvolve
    weights = np.fromfile(asset, '<f4')
    if weights.size != 1117 or not np.isfinite(weights).all():
        raise ValueError("Invalid P121 weights")
    edges = np.r_[0., np.cumsum(dt)] - offset
    centers = (edges[:-1] + edges[1:]) / 2
    jerk = np.linalg.norm(np.diff(cells[:, 3:6], axis=0, prepend=cells[:1, 3:6]), axis=1)
    tokens = []
    for support in supports:
        start = support - 79
        if start < 1:
            continue
        anchor = start + jerk[start:support-12].argmax()
        first = (2*anchor + 1 - 34 - .5)/832
        bounds = first + np.arange(5)*32/832
        if first + .5/832 < max(0, centers[0]) or bounds[-1] - .5/832 > min(8, centers[-1]):
            continue
        left = np.searchsorted(centers, first+.5/832)-1
        right = np.searchsorted(centers, bounds[-1]-.5/832, side='right')+1
        sat = np.abs(axes[left:right].astype(float)) >= 32760
        if sat.any(1).mean() > .2:
            continue
        left = np.searchsorted(edges, first, side='right')-1
        right = np.searchsorted(edges, bounds[-1])
        time = edges[left:right+1]
        hz = 1/dt[left:right].mean()
        radius = round(32*hz/832)
        t = np.arange(-radius, radius+1)/hz
        features = []
        for freq in (80,145,210,275,340):
            phase = 2*np.pi*freq*t
            envelope = np.exp(-.5*(phase/5)**2)
            kernel = envelope*np.exp(1j*phase)
            kernel -= envelope*kernel.real.sum()/envelope.sum()
            kernel /= np.linalg.norm(kernel)
            power = abs(fftconvolve(axes[left:right]/32768, kernel[:,None], mode='same', axes=0))**2
            overlap = np.maximum(0, np.minimum(time[1:,None],bounds[1:])-np.maximum(time[:-1,None],bounds[:-1]))
            features.append(np.log((power.reshape(-1,2,3).sum(2).T @ overlap)*26+1e-9))
        z = np.stack(features,1).ravel()
        z = np.clip((z-weights[:40])/weights[40:80],-6,6)*weights[80:120]
        x = weights[120:672].reshape(12,46) @ np.r_[z,10*sat.mean(0)] + weights[672:684]
        tokens.append(x/(1+np.exp(-x)))
    if len(tokens)<2:
        return base
    x = np.r_[np.mean(tokens,0),np.mean(tokens[-3:],0),(base-10)/5]
    x = weights[684:1084].reshape(16,25) @ x + weights[1084:1100]
    return base + .5*np.tanh(weights[1100:1116] @ (x/(1+np.exp(-x))) + weights[1116])


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('checkpoint', type=Path, nargs='?')
    parser.add_argument('--window', type=Path, help='NPZ with base, cells, supports, axes, dt and offset')
    parser.add_argument('--out', type=Path, default=ASSET)
    args = parser.parse_args()
    if args.window:
        with np.load(args.window) as data:
            print(correct(float(data['base']), data['cells'], data['supports'], data['axes'],
                          data['dt'], float(data['offset']), args.out))
    elif args.checkpoint:
        export(args.checkpoint, args.out)
    else:
        parser.error('Provide a checkpoint or --window')
