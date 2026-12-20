# Glossary

## Market data levels

| Term | Also called     | Contents                                               |
|------|-----------------|--------------------------------------------------------|
| L1   | Top of book     | Best bid and best ask, usually with their sizes        |
| L2   | Market by price | Several price levels per side, size aggregated at each |
| L3   | Market by order | Every individual order, with its own id                |

These come from exchange order books. L3 needs a central book of orders, so it is generally not something an FX
liquidity provider streams.

## FX: volume bands

FX liquidity providers commonly stream a ladder keyed by **size**: a bid and ask for 1M, another for 5M, and so on. It
looks like L2, but there are two different meanings, and a feed must be read as one or the other:

- **Full amount:** the band's price applies to the whole size, from that one provider. Do not add bands together.
- **Sweepable:** the bands are separate layers of liquidity. The price for a large size is the volume-weighted average
  across the layers consumed.

This project models a quote as a ladder of bands. L1 is a ladder with one level, so it needs no separate type. The
instrument (spot, forward, swap, NDF) is a separate field.

## Trading and pricing

- **LP (liquidity provider):** a source of the prices we receive.
- **ESP (executable streaming prices):** prices streamed continuously that a client can trade on.
- **RFQ (request for quote):** a client asks for a price for a given size; we answer with the best few matches, up to 10. Indicative: they cannot be dealt on yet.
- **Overlay:** what the desk sets for one client, on top of its tier's price.
- **Allowance:** how many requests a second a client may send. Over it, the answer is `BUSY`.
- **Client tier:** our grouping of clients, each with its own markup. Separate from the LP's volume bands.
- **Spread / mid:** ask minus bid / the average of the two.
- **Markup:** the amount added to each side for a client tier.
- **Skew:** shifting both sides up or down to attract the trades that reduce our position.
- **Throttling:** limiting how often a price is published.
- **Conflation:** replacing several unprocessed updates with the latest one.

## Low-latency engineering

- **SBE (Simple Binary Encoding):** fixed-layout binary message format defined by an XML schema.
- **Flyweight:** a reusable object that reads and writes fields directly in a buffer, so decoding allocates nothing.
- **Single writer principle:** each piece of mutable state is written by one thread only.
- **Ring buffer:** a fixed-size circular queue of pre-allocated slots.
- **Agent / duty cycle:** an Agrona unit of work, and the loop that repeatedly calls it.
- **Critical thread:** the thread on the latency path. It does not block, allocate or log.
