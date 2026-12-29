// 2309 霓光糖果 (Candy Gloss, 0.10.3): Mirror Black's glass with its moving
// glints, painted in a candy gradient, with the flat eyes of 705 (Candy) and
// without the lower reflector. The look itself is in home-glass.js.
export const CANDY_GLOSS = {
  flatEye: '#310042',
  pigment: {
    axis: { x1: .235, y1: .036, x2: .70, y2: .96 },
    stops: [
      [0, '#ffda69'], [.148, '#ff906a'], [.302, '#ff477a'], [.42, '#f52e87'],
      [.55, '#c127c6'], [.66, '#8b30ef'], [.76, '#5654f2'], [.89, '#2b8afa'], [1, '#58bdff'],
    ],
  },
};

// Repaints the head and the antenna ball with one fixed gradient, after the
// glass tuning has drawn them. `gradient` is native.js's gradient builder.
export function applyPigment(skin, pigment, gradient) {
  for (const key of ['base', 'antenna']) {
    const previous = skin.parts[key];
    previous.remove();
    skin.parts[key] = gradient(skin.defs, 'linearGradient', previous.id, pigment.axis, pigment.stops);
  }
  skin.tunedBase = true;
  // The glass's dark backing in the bevel turns neutral in screen mode, so the
  // contour highlights stay bright over the gradient.
  skin.layers.style.mixBlendMode = 'screen';
}
