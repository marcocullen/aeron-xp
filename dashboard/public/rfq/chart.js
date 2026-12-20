// The round trips over time, one above the other on a log scale: what the page waited, and the part of it over Aeron.
import { clock, duration, tick } from '../format.js';

const MINUTE = 60_000;
/** With a longer break than this between two, there is no line from one to the other. */
const BREAK_MILLIS = 3000;

const SERIES = [['wholeNanos', 'This page', 'line'], ['aeronNanos', 'Over Aeron', 'accent']];

/** Names may come off the network one day, so this goes in as text and never as HTML. */
function tip(title, rows) {
    const root = document.createElement('div');
    const line = (className, ...texts) => {
        const element = root.appendChild(document.createElement('div'));
        element.className = className;
        return texts.map((text, i) => {
            const part = element.appendChild(document.createElement(i === 0 ? 'span' : 'b'));
            part.textContent = text;
            return part;
        });
    };
    line('tip-title', title);
    rows.forEach(([name, value]) => line('tip-row', name, value));
    return root;
}

export class RoundTripChart {
    #chart;

    constructor(element) {
        this.#chart = window.echarts.init(element, null, { renderer: 'canvas' });
        new ResizeObserver(() => this.#chart.resize()).observe(element);
    }

    draw(history) {
        const style = getComputedStyle(document.documentElement);
        const colour = (name) => style.getPropertyValue(`--${name}`).trim();
        const last = history.at(-1)?.time ?? Date.now();
        const first = Math.max(last - 2 * MINUTE, history[0]?.time ?? last);
        const shown = history.filter(({ time }) => time >= first);
        const values = shown.flatMap(({ wholeNanos, aeronNanos }) => [wholeNanos, aeronNanos]).filter((each) => each > 0);
        const line = ([key, name, hue]) => ({
            type: 'line', name, showSymbol: shown.length < 2, symbolSize: 8, connectNulls: false, data: points(shown, key),
            lineStyle: { color: colour(hue), width: 2 }, itemStyle: { color: colour(hue) }, z: 3,
            endLabel: { show: shown.at(-1)?.aeronNanos != null, formatter: name, color: colour('ink'), fontSize: 11, distance: 6 },
        });
        this.#chart.setOption({
            animation: false, textStyle: { fontFamily: 'system-ui, -apple-system, "Segoe UI", sans-serif' },
            grid: { left: 52, right: 74, top: 12, bottom: 24 },
            xAxis: {
                type: 'time', min: first, max: Math.max(last, first + MINUTE / 2), splitLine: { show: false },
                axisLine: { lineStyle: { color: colour('axis') } }, axisTick: { show: false }, splitNumber: 4, minInterval: 5000,
                axisLabel: { color: colour('ink-2'), fontSize: 11, hideOverlap: true, formatter: clock },
            },
            yAxis: {
                // Whole decades, so that it moves seldom.
                type: 'log', min: 10 ** Math.floor(Math.log10(Math.min(1e5, ...values))), max: 10 ** Math.ceil(Math.log10(Math.max(1e7, ...values))),
                axisLabel: { color: colour('ink-2'), fontSize: 11, formatter: tick }, splitLine: { lineStyle: { color: colour('grid') } },
            },
            tooltip: {
                trigger: 'axis', transitionDuration: 0, confine: true, backgroundColor: colour('surface'), borderColor: colour('axis'), borderWidth: 1,
                padding: [7, 10], textStyle: { color: colour('ink'), fontSize: 12 },
                axisPointer: { type: 'line', lineStyle: { color: colour('ink-2'), type: 'solid' } },
                formatter: (found) => {
                    const point = shown.find(({ time }) => time === found[0]?.value[0]);
                    return point ? tip(clock(point.time), point.aeronNanos === null ? [['no answer after', duration(point.wholeNanos)]]
                        : SERIES.map(([key, name]) => [name, duration(point[key])])) : '';
                },
            },
            series: [
                ...SERIES.map(line),
                {
                    type: 'scatter', name: 'Not answered', symbol: 'triangle', symbolSize: 10, z: 4, itemStyle: { color: colour('critical') },
                    data: shown.filter(({ aeronNanos }) => aeronNanos === null).map(({ time, wholeNanos }) => [time, Math.max(1, wholeNanos)]),
                },
            ],
        }, { replaceMerge: ['series'] });
    }
}

/** A null between two points breaks the line: after a pause, and where nobody answered. */
export function points(history, key) {
    const data = [];
    let before = null;
    for (const point of history) {
        if (before !== null && point.time - before > BREAK_MILLIS) {
            data.push([before + 1, null]);
        }
        data.push([point.time, point.aeronNanos === null ? null : point[key]]);
        before = point.time;
    }
    return data;
}
