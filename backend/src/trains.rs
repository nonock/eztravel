//! Trains of the watched way that do not run.
//!
//! PRIM seldom says that a train is cancelled: most often the train just
//! leaves the stop's list, half an hour or more before its time, and stays
//! out of it. A train missing for four polls in a row, while it cannot have
//! left yet, is taken as cancelled; four polls let a train that is only
//! being changed come back first. A train said "cancelled" is notified at
//! once, and "back" if it runs after all: that status is sometimes lifted.
//!
//! Only trains due to leave during the window are followed, from its
//! `trains_from`: those cancelled early are notified when the window opens.
//! Each train ends half an hour after its time, or with its window: how it
//! went is then kept for the statistics.
//!
//! A train cancelled well ahead may never be listed at all. The timetable of
//! the window is read once, so that a train it gives is missing too when
//! later trains are listed but never it.
//!
//! Where trains start, a train missing says less: during a disruption, the
//! list drops trains and lists them again minutes before they leave. So it
//! waits for the end of the line's alert, and, once many departures are gone
//! at once, whatever the reason given, for the end of the window.

use std::collections::BTreeSet;

use jiff::civil::Date;
use jiff::{SignedDuration, Timestamp};
use serde::{Deserialize, Serialize};

use crate::alerts::Notification;
use crate::calendar::Direction;
use crate::departures::{CallStatus, Visit, serves};

/// Polls in a row without a train before it is taken as cancelled.
pub const CONFIRM: u32 = 4;
/// A train due this soon may have left: its absence then says nothing.
const LEAVING: SignedDuration = SignedDuration::from_mins(2);
/// A train is forgotten this long after it was due.
const FORGET_AFTER: SignedDuration = SignedDuration::from_mins(30);

/// A train, as notified.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Train {
    /// Line code ("C01740").
    pub line: String,
    pub mission: Option<String>,
    pub destination: String,
    /// The stop it leaves from, by name.
    pub from: String,
    /// Its departure in the timetable: with the line, what names it.
    pub aimed: Timestamp,
    /// Its departure as last listed: later than `aimed` when it runs late.
    pub expected: Timestamp,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Why {
    /// It left the stop's list before its time.
    Missing,
    /// Due by the timetable, it never showed in the stop's list while later trains did.
    Unlisted,
    /// The operator says so.
    Announced,
}

/// How a followed train went, at its end.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Outcome {
    /// Listed until it could have left.
    Ran,
    /// Out of the list four polls in a row before its time.
    Missing,
    /// Said cancelled by the operator, last it was listed.
    Announced,
}

/// A train followed, as it ended: for the statistics.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Ended {
    pub day: Date,
    pub direction: Direction,
    /// Its `expected` time is the last one listed.
    #[serde(flatten)]
    pub train: Train,
    pub outcome: Outcome,
    /// Notified as cancelled, then listed as running again.
    pub came_back: bool,
}

/// What a train leg's stops list at one poll.
pub struct Seen {
    pub line: String,
    /// The board stop's name.
    pub from: String,
    /// The alight stop's `MonitoringRef`.
    pub alight: String,
    pub board: Vec<Visit>,
    pub arriving: Vec<Visit>,
}

/// A train of the timetable, due to leave during the window on a train leg.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Scheduled {
    pub line: String,
    /// The stop it leaves from, by name, as the live list names it.
    pub from: String,
    pub aimed: Timestamp,
    pub mission: Option<String>,
    pub destination: String,
}

/// The trains followed in the current window. Kept between polls, and across restarts.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Trains {
    window: Option<(Date, Direction)>,
    /// The window whose timetable was read.
    #[serde(default)]
    timetable: Option<(Date, Direction)>,
    followed: Vec<Followed>,
    /// The lines whose trains start at their board stop, as seen in the window:
    /// a terminus drops trains from its list while the line is disrupted, and
    /// lists them again minutes before they leave.
    #[serde(default)]
    origins: Vec<String>,
    /// Those of them whose list lost so many departures at once in the window
    /// that a train absent from it says nothing anymore.
    #[serde(default)]
    unreliable: Vec<String>,
    /// The trains that ended since this was last taken: whoever keeps them takes them.
    #[serde(skip)]
    pub ended: Vec<Ended>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
struct Followed {
    journey: String,
    train: Train,
    /// Polls in a row without it, while it could not have left.
    missing: u32,
    said_cancelled: bool,
    notified: bool,
    #[serde(default)]
    came_back: bool,
    /// Listed live at least once; else only in the timetable.
    #[serde(default = "listed")]
    listed: bool,
}

fn listed() -> bool {
    true
}

impl Trains {
    /// The trains of `line` listed, and not said cancelled, that leave from
    /// `around` before `now` to `around` after, soonest first.
    pub fn around(&self, line: &str, now: Timestamp, around: SignedDuration) -> Vec<Train> {
        let mut trains: Vec<Train> = self
            .followed
            .iter()
            .filter(|followed| {
                followed.train.line == line && followed.listed && !followed.said_cancelled
            })
            .filter(|followed| followed.train.expected.duration_since(now).abs() <= around)
            .map(|followed| followed.train.clone())
            .collect();
        trains.sort_by_key(|train| train.expected);
        trains
    }

    /// Whether the timetable of the window `key` is still to be read.
    pub fn needs_timetable(&self, key: (Date, Direction)) -> bool {
        self.timetable != Some(key)
    }

    /// The window `key` begins: the trains of the one before end.
    fn open(&mut self, key: (Date, Direction)) {
        if self.window == Some(key) {
            return;
        }
        if let Some(previous) = self.window {
            let ended: Vec<Ended> = self
                .followed
                .drain(..)
                .filter_map(|followed| followed.end(previous))
                .collect();
            self.ended.extend(ended);
        }
        self.window = Some(key);
        self.origins.clear();
        self.unreliable.clear();
    }
}

/// The timetable of the window `key`: each train waits to be listed live.
pub fn plan(trains: &mut Trains, key: (Date, Direction), scheduled: &[Scheduled]) {
    trains.open(key);
    trains.timetable = Some(key);
    for train in scheduled {
        trains.followed.push(Followed {
            journey: format!("timetable:{}:{}", train.line, train.aimed),
            train: Train {
                line: train.line.clone(),
                mission: train.mission.clone(),
                destination: train.destination.clone(),
                from: train.from.clone(),
                aimed: train.aimed,
                expected: train.aimed,
            },
            missing: 0,
            said_cancelled: false,
            notified: false,
            came_back: false,
            listed: false,
        });
    }
}

/// Where trains start, this many departures of a line gone at once mean its
/// list fails rather than as many cancellations: most come back minutes
/// before they leave. On other evenings, three at most were gone at once.
const TOO_MANY: usize = 5;

/// A live train and one of the timetable are the same within this.
const SAME_TIME: SignedDuration = SignedDuration::from_secs(90);

impl Followed {
    /// How it went; nothing for a train of the timetable never listed nor confirmed missing.
    fn end(self, (day, direction): (Date, Direction)) -> Option<Ended> {
        if !self.listed && !self.notified && self.missing < CONFIRM {
            return None;
        }
        let outcome = if self.said_cancelled {
            Outcome::Announced
        } else if self.notified || self.missing >= CONFIRM {
            Outcome::Missing
        } else {
            Outcome::Ran
        };
        Some(Ended {
            day,
            direction,
            train: self.train,
            outcome,
            came_back: self.came_back,
        })
    }
}

/// Follows the trains of one poll. `window` is when the window opens and
/// ends; nothing is notified while `notify` is false, before it opens.
pub fn follow(
    trains: &mut Trains,
    key: (Date, Direction),
    window: (Timestamp, Timestamp),
    now: Timestamp,
    seen: &[Seen],
    notify: bool,
    disrupted: &[String],
) -> Vec<Notification> {
    trains.open(key);
    // A train starting here has no arrival, only a departure.
    for leg in seen {
        let starts = leg.board.iter().any(|visit| {
            visit.line == leg.line
                && visit.aimed_arrival.is_none()
                && visit.expected_arrival.is_none()
                && visit.expected_departure.or(visit.aimed_departure).is_some()
        });
        if starts && !trains.origins.contains(&leg.line) {
            trains.origins.push(leg.line.clone());
        }
    }
    let mut notifications = vec![];
    let mut listed: Vec<&str> = vec![];
    for leg in seen {
        for visit in leg.board.iter().filter(|visit| visit.line == leg.line) {
            // A call with no departure ends the journey here: nothing to board.
            let Some(expected) = visit.expected_departure.or(visit.aimed_departure) else {
                continue;
            };
            listed.push(&visit.journey);
            let said_cancelled = visit.status == CallStatus::Cancelled;
            let aimed = visit.aimed_departure.unwrap_or(expected);
            // Followed already, or waiting in the timetable: the nearest in time.
            let known = trains
                .followed
                .iter()
                .position(|followed| followed.journey == visit.journey)
                .or_else(|| {
                    // Only a train of the leg: one of the other way may leave at the same time.
                    serves(visit, expected, (&leg.alight, &leg.arriving))?;
                    trains
                        .followed
                        .iter()
                        .enumerate()
                        .filter(|(_, followed)| !followed.listed && followed.train.line == leg.line)
                        .map(|(index, followed)| {
                            (index, followed.train.aimed.duration_since(aimed).abs())
                        })
                        .filter(|(_, apart)| *apart <= SAME_TIME)
                        .min_by_key(|(_, apart)| *apart)
                        .map(|(index, _)| index)
                });
            if let Some(followed) = known.map(|index| &mut trains.followed[index]) {
                followed.journey = visit.journey.clone();
                followed.listed = true;
                followed.train.aimed = aimed;
                // A train being changed may come back under another mission.
                followed.train.mission = visit.mission.clone();
                followed.train.destination = visit.destination.clone();
                followed.train.expected = expected;
                followed.missing = 0;
                followed.said_cancelled = said_cancelled;
                if followed.notified && !said_cancelled {
                    followed.notified = false;
                    followed.came_back = true;
                    // Once it should have left, too late to tell.
                    if now < expected {
                        notifications.push(Notification::TrainBack {
                            train: followed.train.clone(),
                        });
                    }
                }
                continue;
            }
            let in_window = window.0 <= aimed && aimed < window.1;
            // Long gone, though still listed: it ended already.
            let gone = now.duration_since(expected) >= FORGET_AFTER;
            if !in_window || gone || serves(visit, expected, (&leg.alight, &leg.arriving)).is_none()
            {
                continue;
            }
            trains.followed.push(Followed {
                journey: visit.journey.clone(),
                train: Train {
                    line: leg.line.clone(),
                    mission: visit.mission.clone(),
                    destination: visit.destination.clone(),
                    from: leg.from.clone(),
                    aimed,
                    expected,
                },
                missing: 0,
                said_cancelled,
                notified: false,
                came_back: false,
                listed: true,
            });
        }
    }
    // The halves of one train that part further on leave together: while
    // one leaves, the other gone takes no departure away.
    let leaving: Vec<(String, Timestamp, String)> = trains
        .followed
        .iter()
        .filter(|followed| listed.contains(&followed.journey.as_str()) && !followed.said_cancelled)
        .map(|followed| {
            (
                followed.train.line.clone(),
                followed.train.aimed,
                followed.journey.clone(),
            )
        })
        .collect();
    // A train of the timetable is missing only once later ones of its line are listed.
    let last_listed = |line: &str| {
        seen.iter()
            .filter(|leg| leg.line == line)
            .flat_map(|leg| &leg.board)
            .filter(|visit| visit.line == line)
            .filter_map(|visit| visit.aimed_departure)
            .max()
    };
    for followed in &mut trains.followed {
        let due = followed.listed
            || last_listed(&followed.train.line)
                .is_some_and(|last| last > followed.train.aimed + SAME_TIME);
        if due
            && !listed.contains(&followed.journey.as_str())
            && followed.train.expected.duration_since(now) > LEAVING
        {
            followed.missing += 1;
        }
    }
    let other_half_leaves = |followed: &Followed| {
        leaving.iter().any(|(line, aimed, journey)| {
            *line == followed.train.line
                && *aimed == followed.train.aimed
                && *journey != followed.journey
        })
    };
    if notify {
        // Departures, told or not, that are still to come: the halves of a train are one.
        let gone_at_once = |line: &str| {
            let gone: BTreeSet<Timestamp> = trains
                .followed
                .iter()
                .filter(|followed| {
                    followed.train.line == line
                        && followed.missing >= CONFIRM
                        && !followed.said_cancelled
                        && now < followed.train.expected
                        && !other_half_leaves(followed)
                })
                .map(|followed| followed.train.aimed)
                .collect();
            gone.len()
        };
        let unreliable: Vec<String> = trains
            .origins
            .iter()
            .filter(|line| !trains.unreliable.contains(line) && gone_at_once(line) >= TOO_MANY)
            .cloned()
            .collect();
        trains.unreliable.extend(unreliable);
    }
    for followed in &mut trains.followed {
        // Once it should have left, too late to tell.
        if !notify || followed.notified || now >= followed.train.expected {
            continue;
        }
        if other_half_leaves(followed) {
            continue;
        }
        let why = if followed.said_cancelled {
            Why::Announced
        } else if followed.missing >= CONFIRM {
            // Where its trains start, the line disrupted: gone for now, maybe back
            // later. Its list failing: not to be told from a cancellation.
            let line = &followed.train.line;
            if trains.unreliable.contains(line)
                || trains.origins.contains(line) && disrupted.contains(line)
            {
                continue;
            }
            if followed.listed {
                Why::Missing
            } else {
                Why::Unlisted
            }
        } else {
            continue;
        };
        followed.notified = true;
        notifications.push(Notification::TrainCancelled {
            train: followed.train.clone(),
            why,
        });
    }
    let (kept, forgotten) = std::mem::take(&mut trains.followed)
        .into_iter()
        .partition(|followed| now.duration_since(followed.train.expected) < FORGET_AFTER);
    trains.followed = kept;
    let forgotten: Vec<Followed> = forgotten;
    trains.ended.extend(
        forgotten
            .into_iter()
            .filter_map(|followed| followed.end(key)),
    );
    together(&notifications)
}

/// Several trains of a line cancelled in one poll, as when the window opens
/// on trains cancelled early, are told in one notification.
fn together(notifications: &[Notification]) -> Vec<Notification> {
    let cancelled = |notification: &Notification| match notification {
        Notification::TrainCancelled { train, .. } => Some(train.clone()),
        _ => None,
    };
    let mut told = vec![];
    for notification in notifications {
        let Some(train) = cancelled(notification) else {
            told.push(notification.clone());
            continue;
        };
        let trains: Vec<Train> = notifications
            .iter()
            .filter_map(cancelled)
            .filter(|other| other.line == train.line)
            .collect();
        if trains.len() == 1 {
            told.push(notification.clone());
        } else if trains[0] == train {
            told.push(Notification::TrainsCancelled { trains });
        }
    }
    told
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::departures::parse;
    use jiff::civil::date;
    use serde_json::{Value, json};

    const TUESDAY: Date = date(2026, 11, 3);
    const KEY: (Date, Direction) = (TUESDAY, Direction::Outbound);

    /// A time on Tuesday 3 November 2026, in UTC.
    fn at(time: &str) -> Timestamp {
        format!("2026-11-03T{time}:00Z").parse().unwrap()
    }

    /// The window of the example: 6:45 to 8:15 in Paris.
    fn window() -> (Timestamp, Timestamp) {
        (at("05:45"), at("07:15"))
    }

    /// A train of line L leaving the board stop at `aimed`, towards `destination`.
    fn visit(journey: &str, aimed: &str, expected: &str, status: &str, destination: u32) -> Value {
        json!({
            "RecordedAtTime": "2026-11-03T04:00:00Z",
            "MonitoredVehicleJourney": {
                "LineRef": { "value": "STIF:Line::C01740:" },
                "FramedVehicleJourneyRef": { "DatedVehicleJourneyRef": journey },
                "DestinationRef": { "value": format!("STIF:StopArea:SP:{destination}:") },
                "DestinationName": [{ "value": "Gare Centrale" }],
                "JourneyNote": [{ "value": "PALO" }],
                "MonitoredCall": {
                    "AimedDepartureTime": at(aimed).to_string(),
                    "ExpectedDepartureTime": at(expected).to_string(),
                    "DepartureStatus": status
                }
            }
        })
    }

    fn visits(list: Vec<Value>) -> Vec<Visit> {
        let answer = json!({ "Siri": { "ServiceDelivery": { "StopMonitoringDelivery": [{ "MonitoredStopVisit": list }] } } });
        parse(&serde_json::to_vec(&answer).unwrap()).unwrap()
    }

    /// The board stop lists `board`; the alight stop (SP:200) lists nothing.
    fn seen(board: Vec<Value>) -> Vec<Seen> {
        vec![Seen {
            line: "C01740".into(),
            from: "Les Aubépines".into(),
            alight: "STIF:StopArea:SP:200:".into(),
            board: visits(board),
            arriving: vec![],
        }]
    }

    /// The train j1 of 6:52 UTC, ending at the alight stop.
    fn j1(status: &str) -> Value {
        visit("j1", "06:52", "06:52", status, 200)
    }

    fn train(aimed: &str) -> Train {
        Train {
            line: "C01740".into(),
            mission: Some("PALO".into()),
            destination: "Gare Centrale".into(),
            from: "Les Aubépines".into(),
            aimed: at(aimed),
            expected: at(aimed),
        }
    }

    fn cancelled(why: Why) -> Vec<Notification> {
        vec![Notification::TrainCancelled {
            train: train("06:52"),
            why,
        }]
    }

    /// Polls every two minutes from `from` with what `board` gives, collecting notifications.
    fn polls(
        trains: &mut Trains,
        from: &str,
        count: usize,
        notify: bool,
        board: impl Fn() -> Vec<Value>,
    ) -> Vec<Notification> {
        polls_while(trains, from, count, notify, &[], board)
    }

    /// As [`polls`], while the lines `disrupted` have an alert under way.
    fn polls_while(
        trains: &mut Trains,
        from: &str,
        count: usize,
        notify: bool,
        disrupted: &[String],
        board: impl Fn() -> Vec<Value>,
    ) -> Vec<Notification> {
        let start = at(from);
        (0..count)
            .flat_map(|n| {
                let now = start + SignedDuration::from_mins(2 * n as i64);
                follow(
                    trains,
                    KEY,
                    window(),
                    now,
                    &seen(board()),
                    notify,
                    disrupted,
                )
            })
            .collect()
    }

    /// `visit` passing the board stop: it arrives a minute before it leaves.
    fn passing(mut visit: Value) -> Value {
        let call = &mut visit["MonitoredVehicleJourney"]["MonitoredCall"];
        let departure: Timestamp = call["AimedDepartureTime"]
            .as_str()
            .unwrap()
            .parse()
            .unwrap();
        let arrival = (departure - SignedDuration::from_mins(1)).to_string();
        call["AimedArrivalTime"] = json!(arrival);
        call["ExpectedArrivalTime"] = json!(arrival);
        visit
    }

    /// Trains starting at the board stop at `times`, each named by its time.
    fn starting(times: &[&str]) -> Vec<Value> {
        times
            .iter()
            .map(|time| visit(time, time, time, "onTime", 200))
            .collect()
    }

    /// The trains leaving at `times`, told cancelled together.
    fn together_at(times: &[&str]) -> [Notification; 1] {
        [Notification::TrainsCancelled {
            trains: times.iter().map(|time| train(time)).collect(),
        }]
    }

    #[test]
    fn where_trains_start_many_gone_at_once_are_not_told_until_the_window_ends() {
        let mut trains = Trains::default();
        polls(&mut trains, "05:50", 1, true, || {
            starting(&["06:30", "06:36", "06:42", "06:48", "06:54", "07:10"])
        });
        // Five departures at once.
        assert_eq!(
            polls(&mut trains, "05:52", 6, true, || starting(&["07:10"])),
            []
        );
        assert_eq!(trains.unreliable, ["C01740"]);
        // Most are back, which says nothing; the last one, still gone, stays untold.
        let back = || starting(&["06:30", "06:36", "06:42", "06:48", "07:10"]);
        assert_eq!(polls(&mut trains, "06:04", 6, true, back), []);
        assert_eq!(trains.unreliable, ["C01740"]);
        // What the operator says is told at once all the same.
        let said = || {
            let mut board = starting(&["06:30", "06:36", "06:42", "07:10"]);
            board.push(visit("06:48", "06:48", "06:48", "cancelled", 200));
            board
        };
        assert_eq!(
            polls(&mut trains, "06:16", 1, true, said),
            [Notification::TrainCancelled {
                train: train("06:48"),
                why: Why::Announced
            }]
        );
        // Kept across a restart, and from a state saved before it was kept.
        let saved = serde_json::to_string(&trains).unwrap();
        assert_eq!(serde_json::from_str::<Trains>(&saved).unwrap(), trains);
        let older = saved.replace(r#","unreliable":["C01740"]"#, "");
        assert!(!older.contains("unreliable"));
        let older: Trains = serde_json::from_str(&older).unwrap();
        assert!(older.unreliable.is_empty());
        // The next window starts afresh.
        let next = (TUESDAY, Direction::Inbound);
        follow(&mut trains, next, window(), at("06:20"), &[], true, &[]);
        assert!(trains.unreliable.is_empty());
    }

    #[test]
    fn where_trains_start_fewer_gone_at_once_are_told_those_said_cancelled_apart() {
        let mut trains = Trains::default();
        let listed = || {
            let mut board = starting(&["06:30", "06:36", "06:42", "06:48", "07:00", "07:10"]);
            board.push(visit("06:54", "06:54", "06:54", "cancelled", 200));
            board
        };
        assert_eq!(
            polls(&mut trains, "05:50", 1, true, listed),
            [Notification::TrainCancelled {
                train: train("06:54"),
                why: Why::Announced
            }]
        );
        // Four gone, and the one said cancelled, which is sure.
        assert_eq!(
            polls(&mut trains, "05:52", 4, true, || starting(&[
                "07:00", "07:10"
            ])),
            together_at(&["06:30", "06:36", "06:42", "06:48"])
        );
        assert!(trains.unreliable.is_empty());
        // A fifth with those told still gone: one too many.
        assert_eq!(
            polls(&mut trains, "06:00", 5, true, || starting(&["07:10"])),
            []
        );
        assert_eq!(trains.unreliable, ["C01740"]);
    }

    #[test]
    fn the_halves_of_a_train_gone_count_as_one_departure_and_as_none_when_one_leaves() {
        let mut trains = Trains::default();
        polls(&mut trains, "05:50", 1, true, || {
            let mut board = starting(&["06:30", "06:36", "06:42", "06:48", "06:54", "07:10"]);
            board.push(visit("06:30b", "06:30", "06:31", "onTime", 200));
            board.push(visit("06:54b", "06:54", "06:54", "onTime", 200));
            board
        });
        // Six gone: both halves of the 6:30, and one of the 6:54, whose other half leaves.
        let left = || {
            let mut board = starting(&["07:10"]);
            board.push(visit("06:54b", "06:54", "06:54", "onTime", 200));
            board
        };
        let mut gone: Vec<Train> = ["06:30", "06:36", "06:42", "06:48"].map(train).into();
        gone.push(Train {
            expected: at("06:31"),
            ..train("06:30")
        });
        assert_eq!(
            polls(&mut trains, "05:52", 4, true, left),
            [Notification::TrainsCancelled { trains: gone }]
        );
        assert!(trains.unreliable.is_empty());
    }

    #[test]
    fn trains_gone_one_after_the_other_are_told() {
        let mut trains = Trains::default();
        let (early, late) = (["06:00", "06:06", "06:12"], ["06:40", "06:46", "06:52"]);
        polls(&mut trains, "05:46", 1, true, || {
            [starting(&early), starting(&late), starting(&["07:10"])].concat()
        });
        let without_early = || [starting(&late), starting(&["07:10"])].concat();
        assert_eq!(
            polls(&mut trains, "05:48", 13, true, without_early),
            together_at(&early)
        );
        // The first three should have left: three gone at once again, not six.
        assert_eq!(
            polls(&mut trains, "06:14", 4, true, || starting(&["07:10"])),
            together_at(&late)
        );
        assert!(trains.unreliable.is_empty());
    }

    #[test]
    fn many_gone_at_once_are_told_where_trains_only_pass() {
        let gone = ["06:30", "06:36", "06:42", "06:48", "06:54"];
        let pass = |times: &[&str]| starting(times).into_iter().map(passing).collect::<Vec<_>>();
        let mut trains = Trains::default();
        polls(&mut trains, "05:50", 1, true, || {
            [pass(&gone), pass(&["07:10"])].concat()
        });
        assert_eq!(
            polls(&mut trains, "05:52", 4, true, || pass(&["07:10"])),
            together_at(&gone)
        );
        assert!(trains.unreliable.is_empty());
    }

    #[test]
    fn many_gone_at_once_before_the_window_opens_do_not_count() {
        let all = ["06:30", "06:36", "06:42", "06:48", "06:54", "07:10"];
        let mut trains = Trains::default();
        polls(&mut trains, "05:20", 1, false, || starting(&all));
        polls(&mut trains, "05:22", 6, false, || starting(&["07:10"]));
        // All back but one before it opens.
        let back = || starting(&["06:30", "06:36", "06:42", "06:48", "07:10"]);
        polls(&mut trains, "05:34", 1, false, back);
        assert_eq!(
            polls(&mut trains, "05:46", 1, true, back),
            [Notification::TrainCancelled {
                train: train("06:54"),
                why: Why::Missing
            }]
        );
        assert!(trains.unreliable.is_empty());
    }

    #[test]
    fn where_trains_start_one_gone_while_its_line_is_disrupted_is_told_only_after() {
        // A terminus drops trains from its list during a disruption, and lists
        // them again minutes before they leave.
        let disrupted = ["C01740".to_string()];
        let mut trains = Trains::default();
        let listed = || vec![j1("onTime")];
        assert_eq!(
            polls_while(&mut trains, "05:50", 1, true, &disrupted, listed),
            []
        );
        assert_eq!(
            polls_while(&mut trains, "05:52", 4, true, &disrupted, Vec::new),
            []
        );
        // The disruption over, still gone: told then.
        assert_eq!(
            polls_while(&mut trains, "06:00", 1, true, &[], Vec::new),
            cancelled(Why::Missing)
        );
    }

    #[test]
    fn where_trains_pass_one_gone_during_a_disruption_is_told() {
        let disrupted = ["C01740".to_string()];
        let mut trains = Trains::default();
        let listed = || vec![passing(j1("onTime"))];
        polls_while(&mut trains, "05:50", 1, true, &disrupted, listed);
        assert_eq!(
            polls_while(&mut trains, "05:52", 4, true, &disrupted, Vec::new),
            cancelled(Why::Missing)
        );
        // Nor does another line's alert quiet one where trains start.
        let mut trains = Trains::default();
        let other = ["C02000".to_string()];
        polls_while(&mut trains, "05:50", 1, true, &other, || vec![j1("onTime")]);
        assert_eq!(
            polls_while(&mut trains, "05:52", 4, true, &other, Vec::new),
            cancelled(Why::Missing)
        );
    }

    #[test]
    fn where_trains_start_one_of_the_timetable_never_listed_waits_for_the_disruption_to_end() {
        let disrupted = ["C01740".to_string()];
        let mut trains = Trains::default();
        plan(&mut trains, KEY, &[scheduled("06:52"), scheduled("07:02")]);
        let later = || vec![visit("j2", "07:02", "07:02", "onTime", 200)];
        assert_eq!(
            polls_while(&mut trains, "05:50", 4, true, &disrupted, later),
            []
        );
        assert_eq!(
            polls_while(&mut trains, "05:58", 1, true, &[], later),
            cancelled(Why::Unlisted)
        );
    }

    #[test]
    fn where_trains_start_is_known_for_the_window_only() {
        let disrupted = ["C01740".to_string()];
        let mut trains = Trains::default();
        polls_while(&mut trains, "05:50", 1, true, &disrupted, || {
            vec![j1("onTime")]
        });
        assert_eq!(trains.origins, ["C01740"]);
        // Kept across a restart; a state saved before still reads.
        let saved = serde_json::to_string(&trains).unwrap();
        assert_eq!(serde_json::from_str::<Trains>(&saved).unwrap(), trains);
        let older = saved.replace(r#","origins":["C01740"]"#, "");
        assert!(!older.contains("origins"));
        assert!(serde_json::from_str::<Trains>(&older).is_ok());
        // The evening's board is another stop.
        let evening = (TUESDAY, Direction::Inbound);
        follow(
            &mut trains,
            evening,
            window(),
            at("15:00"),
            &[],
            true,
            &disrupted,
        );
        assert!(trains.origins.is_empty());
    }

    /// A train of line L in the timetable, due to leave the board stop at `aimed`.
    fn scheduled(aimed: &str) -> Scheduled {
        Scheduled {
            line: "C01740".into(),
            from: "Les Aubépines".into(),
            aimed: at(aimed),
            mission: Some("PALO".into()),
            destination: "Gare Centrale".into(),
        }
    }

    #[test]
    fn a_train_of_the_timetable_never_listed_is_cancelled_once_later_ones_are() {
        let mut trains = Trains::default();
        assert!(trains.needs_timetable(KEY));
        plan(&mut trains, KEY, &[scheduled("06:52"), scheduled("07:02")]);
        assert!(!trains.needs_timetable(KEY));
        assert!(trains.needs_timetable((TUESDAY, Direction::Inbound)));
        // Only the 7:02 shows: the 6:52 never does, though it would come first.
        let later = || vec![visit("j2", "07:02", "07:02", "onTime", 200)];
        assert_eq!(polls(&mut trains, "05:50", 3, true, later), []);
        assert_eq!(
            polls(&mut trains, "05:56", 1, true, later),
            cancelled(Why::Unlisted)
        );
        assert_eq!(polls(&mut trains, "05:58", 1, true, later), []);
        // Kept as missing once forgotten; the 7:02 ran.
        polls(&mut trains, "07:40", 1, true, Vec::new);
        let ended: Vec<_> = trains
            .ended
            .iter()
            .map(|ended| (ended.train.aimed, ended.outcome))
            .collect();
        assert_eq!(
            ended,
            [(at("06:52"), Outcome::Missing), (at("07:02"), Outcome::Ran)]
        );
    }

    #[test]
    fn a_listed_train_takes_its_place_in_the_timetable() {
        let mut trains = Trains::default();
        plan(&mut trains, KEY, &[scheduled("06:52")]);
        assert_eq!(
            polls(&mut trains, "05:50", 1, true, || vec![j1("onTime")]),
            []
        );
        // One train, not two.
        assert_eq!(trains.followed.len(), 1);
        assert_eq!(trains.followed[0].journey, "j1");
        // Then gone from the list: missing the usual way.
        assert_eq!(polls(&mut trains, "05:52", 3, true, Vec::new), []);
        assert_eq!(
            polls(&mut trains, "05:58", 1, true, Vec::new),
            cancelled(Why::Missing)
        );
    }

    #[test]
    fn a_train_of_the_other_way_does_not_take_the_place_of_one_of_the_timetable() {
        let mut trains = Trains::default();
        plan(&mut trains, KEY, &[scheduled("06:52")]);
        // A minute before at the board stop, listed first, but not to the alight stop.
        let board = || vec![visit("k1", "06:51", "06:51", "onTime", 300), j1("onTime")];
        assert_eq!(polls(&mut trains, "05:50", 1, true, board), []);
        let followed: Vec<&str> = trains
            .followed
            .iter()
            .map(|followed| followed.journey.as_str())
            .collect();
        assert_eq!(followed, ["j1"]);
    }

    #[test]
    fn a_train_of_the_timetable_beyond_the_list_is_not_missing() {
        let mut trains = Trains::default();
        plan(&mut trains, KEY, &[scheduled("07:10")]);
        // The list does not reach it yet.
        assert_eq!(
            polls(&mut trains, "05:50", 6, true, || vec![j1("onTime")]),
            []
        );
        // A minute and a half apart, under another mission, it is the same train.
        let renamed = || {
            let mut later = visit("j9", "07:11", "07:11", "onTime", 200);
            later["MonitoredVehicleJourney"]["JourneyNote"] = json!([{ "value": "PILO" }]);
            vec![j1("onTime"), later]
        };
        assert_eq!(polls(&mut trains, "06:02", 6, true, renamed), []);
        let journeys: Vec<&str> = trains
            .followed
            .iter()
            .map(|followed| followed.journey.as_str())
            .collect();
        assert_eq!(journeys, ["j9", "j1"]);
    }

    #[test]
    fn a_train_of_the_timetable_never_confirmed_is_not_kept() {
        let mut trains = Trains::default();
        plan(&mut trains, KEY, &[scheduled("07:10")]);
        polls(&mut trains, "05:50", 1, true, || vec![j1("onTime")]);
        // The next window ends this one: of the 7:10, nothing is known.
        follow(
            &mut trains,
            (TUESDAY, Direction::Inbound),
            window(),
            at("15:00"),
            &[],
            false,
            &[],
        );
        let ended: Vec<_> = trains.ended.iter().map(|ended| ended.train.aimed).collect();
        assert_eq!(ended, [at("06:52")]);
    }

    #[test]
    fn a_train_saved_by_the_previous_version_was_listed() {
        let saved = r#"{"window":["2026-11-03","outbound"],"followed":[{"journey":"j1","train":{"line":"C01740","mission":"PALO","destination":"Gare Centrale","from":"Les Aubépines","aimed":"2026-11-03T06:52:00Z","expected":"2026-11-03T06:52:00Z"},"missing":0,"said_cancelled":false,"notified":false}]}"#;
        let mut trains: Trains = serde_json::from_str(saved).unwrap();
        assert!(trains.needs_timetable(KEY));
        assert_eq!(polls(&mut trains, "05:50", 3, true, Vec::new), []);
        assert_eq!(
            polls(&mut trains, "05:56", 1, true, Vec::new),
            cancelled(Why::Missing)
        );
    }

    #[test]
    fn a_train_missing_four_polls_in_a_row_is_cancelled() {
        let mut trains = Trains::default();
        assert_eq!(
            polls(&mut trains, "05:50", 1, true, || vec![j1("onTime")]),
            []
        );
        assert_eq!(polls(&mut trains, "05:52", 3, true, Vec::new), []);
        assert_eq!(
            polls(&mut trains, "05:58", 1, true, Vec::new),
            cancelled(Why::Missing)
        );
        // Said once.
        assert_eq!(polls(&mut trains, "06:00", 5, true, Vec::new), []);
    }

    #[test]
    fn a_train_back_before_the_fourth_poll_is_not_cancelled() {
        // As a train being changed: it leaves the list, then comes back under a new mission.
        let mut trains = Trains::default();
        polls(&mut trains, "05:50", 1, true, || vec![j1("onTime")]);
        assert_eq!(polls(&mut trains, "05:52", 3, true, Vec::new), []);
        assert_eq!(
            polls(&mut trains, "05:58", 1, true, || vec![j1("onTime")]),
            []
        );
        // Counted again from the start.
        assert_eq!(polls(&mut trains, "06:00", 3, true, Vec::new), []);
    }

    #[test]
    fn a_train_that_may_have_left_is_not_missing() {
        let mut trains = Trains::default();
        polls(&mut trains, "06:44", 1, true, || vec![j1("onTime")]);
        // Missing at 6:46 and 6:48; from 6:50, it may be gone: it was due at 6:52.
        assert_eq!(polls(&mut trains, "06:46", 6, true, Vec::new), []);
    }

    #[test]
    fn trains_missing_before_the_window_are_notified_when_it_opens() {
        let mut trains = Trains::default();
        assert_eq!(
            polls(&mut trains, "04:30", 1, false, || vec![j1("onTime")]),
            []
        );
        assert_eq!(polls(&mut trains, "04:32", 10, false, Vec::new), []);
        assert_eq!(
            polls(&mut trains, "05:45", 1, true, Vec::new),
            cancelled(Why::Missing)
        );
    }

    #[test]
    fn a_train_said_cancelled_is_notified_at_once_then_back_if_it_runs() {
        let mut trains = Trains::default();
        assert_eq!(
            polls(&mut trains, "06:00", 1, true, || vec![j1("cancelled")]),
            cancelled(Why::Announced)
        );
        assert_eq!(
            polls(&mut trains, "06:02", 2, true, || vec![j1("cancelled")]),
            []
        );
        // Gone after being said cancelled: nothing more to say.
        assert_eq!(polls(&mut trains, "06:06", 5, true, Vec::new), []);
        assert_eq!(
            polls(&mut trains, "06:16", 1, true, || vec![j1("delayed")]),
            vec![Notification::TrainBack {
                train: train("06:52")
            }]
        );
        assert_eq!(
            polls(&mut trains, "06:18", 2, true, || vec![j1("onTime")]),
            []
        );
    }

    #[test]
    fn a_late_train_is_named_as_last_listed() {
        // Late, then cancelled after its timetable time; back under another mission.
        let mut trains = Trains::default();
        polls(&mut trains, "06:50", 1, true, || {
            vec![visit("j1", "06:52", "07:05", "delayed", 200)]
        });
        let late = Train {
            expected: at("07:05"),
            ..train("06:52")
        };
        assert_eq!(
            polls(&mut trains, "06:58", 1, true, || vec![visit(
                "j1",
                "06:52",
                "07:05",
                "cancelled",
                200
            )]),
            vec![Notification::TrainCancelled {
                train: late.clone(),
                why: Why::Announced
            }]
        );
        let mut changed = visit("j1", "06:52", "07:08", "onTime", 200);
        changed["MonitoredVehicleJourney"]["JourneyNote"] = json!([{ "value": "PILO" }]);
        assert_eq!(
            polls(&mut trains, "07:00", 1, true, || vec![changed.clone()]),
            vec![Notification::TrainBack {
                train: Train {
                    mission: Some("PILO".into()),
                    expected: at("07:08"),
                    ..late
                }
            }]
        );
    }

    #[test]
    fn half_of_a_train_gone_says_nothing_while_the_other_half_leaves() {
        // The halves of one train that part further on, both stopping where the leg ends.
        let half = |status: &str| visit("j1b", "06:52", "06:53", status, 200);
        let both_gone = [Notification::TrainsCancelled {
            trains: vec![
                train("06:52"),
                Train {
                    expected: at("06:53"),
                    ..train("06:52")
                },
            ],
        }];
        // Said cancelled.
        let mut trains = Trains::default();
        assert_eq!(
            polls(&mut trains, "06:00", 2, true, || vec![
                j1("cancelled"),
                half("onTime")
            ]),
            []
        );
        // Gone from the list.
        let mut trains = Trains::default();
        polls(&mut trains, "05:50", 1, true, || {
            vec![j1("onTime"), half("onTime")]
        });
        assert_eq!(
            polls(&mut trains, "05:52", 5, true, || vec![half("onTime")]),
            []
        );
        // The other half cancelled as well: the train is gone.
        assert_eq!(
            polls(&mut trains, "06:02", 1, true, || vec![half("cancelled")]),
            both_gone
        );
    }

    #[test]
    fn trains_cancelled_early_are_told_together_when_the_window_opens() {
        let mut trains = Trains::default();
        let board = || {
            vec![
                visit("j1", "06:52", "06:52", "cancelled", 200),
                visit("j2", "07:02", "07:02", "cancelled", 200),
                visit("j3", "07:10", "07:10", "onTime", 200),
            ]
        };
        assert_eq!(polls(&mut trains, "05:30", 1, false, board), []);
        assert_eq!(
            polls(&mut trains, "05:45", 1, true, board),
            [Notification::TrainsCancelled {
                trains: vec![train("06:52"), train("07:02")]
            }]
        );
        // One alone is told alone.
        let mut alone = Trains::default();
        assert_eq!(
            polls(&mut alone, "05:45", 1, true, || vec![j1("cancelled")]),
            cancelled(Why::Announced)
        );
    }

    #[test]
    fn a_train_gone_by_its_time_is_said_neither_cancelled_nor_back() {
        let mut trains = Trains::default();
        polls(&mut trains, "06:40", 1, true, || vec![j1("onTime")]);
        // Said cancelled once it should have left: too late to tell.
        assert_eq!(
            polls(&mut trains, "06:54", 1, true, || vec![j1("cancelled")]),
            []
        );
        // Said cancelled in time, then running once it should have left.
        let mut back = Trains::default();
        assert_eq!(
            polls(&mut back, "06:40", 1, true, || vec![j1("cancelled")]),
            cancelled(Why::Announced)
        );
        assert_eq!(
            polls(&mut back, "06:54", 1, true, || vec![j1("onTime")]),
            []
        );
    }

    #[test]
    fn the_trains_around_now_leave_up_to_half_an_hour_before_or_after() {
        let mut trains = Trains::default();
        let board = || {
            vec![
                visit("j1", "06:00", "06:08", "delayed", 200),
                // Cancelled: it does not run late.
                visit("j2", "06:10", "06:10", "cancelled", 200),
                visit("j3", "06:40", "06:46", "delayed", 200),
                // Beyond half an hour from now.
                visit("j4", "07:00", "07:00", "onTime", 200),
            ]
        };
        polls(&mut trains, "05:50", 1, true, board);
        let half_an_hour = SignedDuration::from_mins(30);
        let around: Vec<Timestamp> = trains
            .around("C01740", at("06:20"), half_an_hour)
            .iter()
            .map(|train| train.aimed)
            .collect();
        assert_eq!(around, [at("06:00"), at("06:40")]);
        assert_eq!(trains.around("C09999", at("06:20"), half_an_hour), []);
    }

    #[test]
    fn a_train_said_cancelled_then_lifted_before_the_window_says_nothing() {
        let mut trains = Trains::default();
        polls(&mut trains, "05:00", 1, false, || vec![j1("cancelled")]);
        polls(&mut trains, "05:02", 1, false, || vec![j1("onTime")]);
        assert_eq!(
            polls(&mut trains, "05:45", 1, true, || vec![j1("onTime")]),
            []
        );
    }

    #[test]
    fn only_the_trains_of_the_window_that_take_the_leg_are_followed() {
        let mut trains = Trains::default();
        let board = || {
            vec![
                // Before the window opens, and after it ends.
                visit("j0", "05:40", "05:40", "onTime", 200),
                visit("j9", "07:15", "07:15", "onTime", 200),
                // The other way: it ends elsewhere and is not listed at the alight stop.
                visit("j4", "06:10", "06:10", "onTime", 50),
            ]
        };
        polls(&mut trains, "05:30", 1, true, board);
        assert_eq!(polls(&mut trains, "05:32", 5, true, Vec::new), []);
        assert_eq!(trains.followed, []);
    }

    #[test]
    fn a_train_listed_at_the_alight_stop_later_takes_the_leg() {
        let mut trains = Trains::default();
        let mut seen = seen(vec![visit("j2", "06:20", "06:20", "onTime", 50)]);
        seen[0].arriving = visits(vec![visit("j2", "06:35", "06:35", "onTime", 50)]);
        follow(&mut trains, KEY, window(), at("06:00"), &seen, true, &[]);
        assert_eq!(trains.followed.len(), 1);
        // Another line's trains are not this leg's.
        let mut other = Trains::default();
        seen[0].line = "C09999".into();
        follow(&mut other, KEY, window(), at("06:00"), &seen, true, &[]);
        assert_eq!(other.followed, []);
    }

    #[test]
    fn a_train_is_forgotten_after_its_time_and_at_a_new_window() {
        let mut trains = Trains::default();
        polls(&mut trains, "06:00", 1, true, || vec![j1("onTime")]);
        polls(&mut trains, "07:21", 1, true, Vec::new);
        assert_eq!(trains.followed.len(), 1);
        polls(&mut trains, "07:22", 1, true, Vec::new);
        assert_eq!(trains.followed, []);

        polls(&mut trains, "06:00", 1, true, || vec![j1("onTime")]);
        let evening = (TUESDAY, Direction::Inbound);
        follow(&mut trains, evening, window(), at("15:00"), &[], true, &[]);
        assert_eq!(trains.followed, []);
    }

    /// The train j1 of 6:52 on Tuesday morning, as it ended.
    fn ended(expected: &str, outcome: Outcome, came_back: bool) -> Ended {
        Ended {
            day: TUESDAY,
            direction: Direction::Outbound,
            train: Train {
                expected: at(expected),
                ..train("06:52")
            },
            outcome,
            came_back,
        }
    }

    #[test]
    fn a_train_that_left_ends_as_it_ran_once_forgotten() {
        let mut trains = Trains::default();
        polls(&mut trains, "06:00", 1, true, || {
            vec![visit("j1", "06:52", "06:55", "delayed", 200)]
        });
        polls(&mut trains, "07:24", 1, true, Vec::new);
        assert_eq!(trains.ended, []);
        polls(&mut trains, "07:25", 1, true, Vec::new);
        assert_eq!(trains.ended, [ended("06:55", Outcome::Ran, false)]);
        // Taken by whoever records them: not given twice.
        trains.ended.clear();
        polls(&mut trains, "07:27", 1, true, Vec::new);
        assert_eq!(trains.ended, []);
    }

    #[test]
    fn a_cancelled_train_ends_as_cancelled_and_says_why() {
        let mut missing = Trains::default();
        polls(&mut missing, "05:50", 1, true, || vec![j1("onTime")]);
        polls(&mut missing, "05:52", 4, true, Vec::new);
        polls(&mut missing, "07:22", 1, true, Vec::new);
        assert_eq!(missing.ended, [ended("06:52", Outcome::Missing, false)]);
        // Missing before the window, never notified since: cancelled all the same.
        let mut early = Trains::default();
        polls(&mut early, "04:30", 1, false, || vec![j1("onTime")]);
        polls(&mut early, "04:32", 4, false, Vec::new);
        polls(&mut early, "07:22", 1, false, Vec::new);
        assert_eq!(early.ended, [ended("06:52", Outcome::Missing, false)]);
        let mut announced = Trains::default();
        polls(&mut announced, "06:00", 1, true, || vec![j1("cancelled")]);
        polls(&mut announced, "07:22", 1, true, Vec::new);
        assert_eq!(announced.ended, [ended("06:52", Outcome::Announced, false)]);
    }

    #[test]
    fn a_train_said_cancelled_that_ran_after_all_says_so() {
        let mut trains = Trains::default();
        polls(&mut trains, "06:00", 1, true, || vec![j1("cancelled")]);
        polls(&mut trains, "06:02", 1, true, || vec![j1("onTime")]);
        polls(&mut trains, "07:22", 1, true, Vec::new);
        assert_eq!(trains.ended, [ended("06:52", Outcome::Ran, true)]);
    }

    #[test]
    fn the_trains_of_a_window_end_with_it() {
        let mut trains = Trains::default();
        polls(&mut trains, "06:00", 1, true, || vec![j1("onTime")]);
        let evening = (TUESDAY, Direction::Inbound);
        follow(&mut trains, evening, window(), at("15:00"), &[], true, &[]);
        assert_eq!(trains.ended, [ended("06:52", Outcome::Ran, false)]);
        // Remembered with the trains, as they are kept between polls.
        let saved = serde_json::to_string(&trains).unwrap();
        assert!(!saved.contains("ended"), "{saved}");
    }

    #[test]
    fn a_train_without_a_timetable_time_keeps_its_expected_one() {
        let mut trains = Trains::default();
        let mut board = j1("cancelled");
        board["MonitoredVehicleJourney"]["MonitoredCall"]
            .as_object_mut()
            .unwrap()
            .remove("AimedDepartureTime");
        assert_eq!(
            follow(
                &mut trains,
                KEY,
                window(),
                at("06:00"),
                &seen(vec![board]),
                true,
                &[],
            ),
            cancelled(Why::Announced)
        );
        // A call that only arrives here is nothing to board.
        let mut arrival = j1("onTime");
        let call = arrival["MonitoredVehicleJourney"]["MonitoredCall"]
            .as_object_mut()
            .unwrap();
        call.remove("AimedDepartureTime");
        call.remove("ExpectedDepartureTime");
        let mut other = Trains::default();
        follow(
            &mut other,
            KEY,
            window(),
            at("06:00"),
            &seen(vec![arrival]),
            true,
            &[],
        );
        assert_eq!(other.followed, []);
    }

    #[test]
    fn the_trains_followed_survive_a_restart() {
        let mut trains = Trains::default();
        polls(&mut trains, "06:00", 1, true, || vec![j1("onTime")]);
        let saved = serde_json::to_string(&trains).unwrap();
        assert_eq!(serde_json::from_str::<Trains>(&saved).unwrap(), trains);
    }
}
